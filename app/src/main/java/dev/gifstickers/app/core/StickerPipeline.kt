package dev.gifstickers.app.core

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore

/** The platform-specific half of the pipeline: scaling and still-WebP encoding. */
interface ImageOps {
    /** Draws the source canvas into [out] (size x size ARGB), scaled, cropped and masked as configured. */
    fun render(src: IntArray, srcWidth: Int, srcHeight: Int, out: IntArray)

    /** Encodes [width] x [height] ARGB pixels as a still lossy WebP at [quality] (0..100). */
    fun encodeWebp(pixels: IntArray, width: Int, height: Int, quality: Int): ByteArray
}

data class PipelineOptions(
    val maxBytes: Int = 500 * 1024,
    /** Target frame rate. Only lowered when nothing else gets the sticker under [maxBytes]. */
    val fps: Int = 25,
    val longMode: LongGifMode = LongGifMode.SPEED_UP,
    /** Freeze picture areas that only shimmer (GIF dither, camera noise) so real motion gets the bytes. */
    val freezeNoise: Boolean = true,
    /**
     * Keep the frame rate even if that takes strong freezing (blocky patches in grainy GIFs).
     * Off: the frame rate goes down to 15 fps first.
     */
    val framesFirst: Boolean = false,
    val size: Int = 512,
    val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    /** Rendered frame crops are kept in memory up to this many pixels; beyond that each pass re-decodes. */
    val cacheBudgetPixels: Long = 10_000_000,
)

class PipelineResult(
    val webp: ByteArray,
    val frames: Int,
    val durationMs: Int,
    val quality: Int,
    /** Frame rate the sticker was made at. */
    val fps: Int,
    /** Block threshold used for noise freezing (0 = none). */
    val freeze: Int,
    /** The first frame, size x size ARGB, used for thumbnails and the tray icon. */
    val firstFrame: IntArray,
    /** Side of the square canvas in pixels. */
    val size: Int,
    /** The frame plan that produced this result (before identical frames were merged). */
    val plan: List<PlannedFrame>,
)

class CancelledException : Exception("Cancelled")

class StickerTooBigException(message: String) : Exception(message)

/**
 * GIF in, WhatsApp sticker out: square animated WebP, at most 10 s, at most [PipelineOptions.maxBytes].
 * WhatsApp's rules say 512 x 512 and 500 KB; smaller canvases and bigger files are opt-in.
 *
 * What makes it smooth, learned from measuring real stickers:
 * 1. Even timing: GIFs faster than the target rate are resampled to a constant rate
 *    ([Timeline.steady]); slower ones keep their own timing exactly ([Timeline.source]).
 * 2. Picture areas that only shimmer are frozen in small blocks, so the bytes go to the
 *    parts that really move; quality is searched as high as the size allows.
 * 3. Strong freezing leaves visible blocky patches in grainy GIFs, so by default the frame
 *    rate goes down to 15 fps before freezing gets stronger than the gentle level
 *    ([PipelineOptions.framesFirst] keeps the frame rate instead).
 * 4. Each frame stores only the rectangle that changed; when it can, it is alpha-blended
 *    over the previous frame with unchanged pixels transparent, which costs almost nothing.
 */
class StickerPipeline(
    private val gif: GifDecoder,
    private val ops: ImageOps,
    private val opts: PipelineOptions = PipelineOptions(),
    private val onProgress: (String) -> Unit = {},
    private val isCancelled: () -> Boolean = { false },
) {
    private class Crop(
        val x: Int, val y: Int, val w: Int, val h: Int, var durationMs: Int, var pixels: IntArray?, val blend: Boolean,
    )

    private class Prepared(
        val plan: List<PlannedFrame>, val crops: List<Crop>, val cached: Boolean, val firstFrame: IntArray, val freeze: Int,
    )

    fun run(): PipelineResult {
        val delays = IntArray(gif.frames.size) { gif.frames[it].delayMs }
        // Frame steps to try, finest first: the target rate, or the GIF's own timing if it's no
        // faster than that; then fallbacks, only used when nothing else fits.
        val target = 1000.0 / opts.fps
        val active = Timeline.activeStepMs(delays, opts.longMode)
        val ownTiming = active >= target * 0.95
        val base = if (ownTiming) active else target
        fun planFor(stepMs: Double) =
            if (ownTiming && stepMs == base) Timeline.source(delays, opts.longMode)
            else Timeline.steady(delays, stepMs, opts.longMode)
        val ladder = listOf(base) + listOf(20, 15, 12, 10, 8, 6).map { 1000.0 / it }.filter { it > base * 1.05 }
        fun fps(stepMs: Double) = Math.round(1000.0 / stepMs).toInt()
        fun levels(index: Int): List<Pair<Int, Int>> {
            val last = index == ladder.size - 1
            return if (!opts.freezeNoise) listOf(0 to (if (last) Q_FLOOR else Q_KEEP))
            else FREEZE_LEVELS.mapIndexed { j, lv -> if (last && j == FREEZE_LEVELS.size - 1) lv.first to Q_FLOOR else lv }
        }

        // Which frame rate gets which freezing, in order of preference.
        val attempts = ArrayList<Pair<Double, List<Pair<Int, Int>>>>()
        if (opts.freezeNoise && !opts.framesFirst) {
            // Picture first: strong freezing leaves blocky patches in grainy GIFs, so the frame
            // rate drops to 15 fps before the freezing gets stronger than the gentle level.
            // A clean picture at decent quality beats any freezing, so that comes first.
            for (stepMs in ladder) if (fps(stepMs) >= PICTURE_MIN_FPS) attempts.add(stepMs to listOf(0 to Q_CLEAN, FREEZE_LEVELS[0]))
            for ((i, stepMs) in ladder.withIndex()) {
                val f = fps(stepMs)
                if (f > STRONG_MAX_FPS && i < ladder.size - 1) continue
                attempts.add(stepMs to if (f >= PICTURE_MIN_FPS) levels(i).drop(1) else levels(i))
            }
        } else {
            for ((i, stepMs) in ladder.withIndex()) attempts.add(stepMs to levels(i))
        }

        val pool = Executors.newFixedThreadPool(opts.threads)
        try {
            // Cartoon-like GIFs usually fit untouched at high quality: try that first.
            val topPlan = planFor(base)
            onProgress("${fps(base)} fps · quality $Q_MAX")
            val exact = prepare(topPlan, 0)
            val exactBytes = encodePass(exact, Q_MAX, pool)
            if (exactBytes.size <= opts.maxBytes) return result(exact, exactBytes, Q_MAX, fps(base))

            for ((stepMs, lv) in attempts) {
                val plan = planFor(stepMs)
                val f = fps(stepMs)
                // The gentlest freeze level that fits at its quality floor, then the best quality there.
                var found: Triple<Prepared, Int, ByteArray>? = null
                for ((freeze, floor) in lv) {
                    val p = prepare(plan, freeze)
                    onProgress("$f fps · smoothing $freeze · quality $floor")
                    val b = encodePass(p, floor, pool)
                    if (b.size <= opts.maxBytes) {
                        found = Triple(p, floor, b)
                        break
                    }
                }
                val (p, floor, low) = found ?: continue
                var lo = floor
                var loBytes = low
                var hi = Q_MAX + 1
                while (hi - lo > 4) {
                    val mid = (lo + hi) / 2
                    onProgress("$f fps · quality $mid")
                    val b = encodePass(p, mid, pool)
                    if (b.size <= opts.maxBytes) {
                        lo = mid
                        loBytes = b
                    } else {
                        hi = mid
                    }
                }
                return result(p, loBytes, lo, f)
            }
            throw StickerTooBigException("Can't get this GIF under ${opts.maxBytes / 1024} KB")
        } finally {
            pool.shutdownNow()
        }
    }

    private fun result(p: Prepared, bytes: ByteArray, quality: Int, fps: Int) = PipelineResult(
        webp = bytes,
        frames = p.crops.size,
        durationMs = p.crops.sumOf { it.durationMs },
        quality = quality,
        fps = fps,
        freeze = p.freeze,
        firstFrame = p.firstFrame,
        size = opts.size,
        plan = p.plan,
    )

    private fun prepare(plan: List<PlannedFrame>, freeze: Int): Prepared {
        val crops = ArrayList<Crop>()
        var pixels = 0L
        var keep = true
        val first = walk(plan, freeze) { c ->
            crops.add(c)
            pixels += c.w.toLong() * c.h
            if (keep && pixels > opts.cacheBudgetPixels) {
                keep = false
                for (k in crops) k.pixels = null
            }
            if (!keep) c.pixels = null
        }
        return Prepared(plan, crops, keep, first, freeze)
    }

    private fun encodePass(p: Prepared, quality: Int, pool: ExecutorService): ByteArray {
        val inFlight = Semaphore(opts.threads * 2)
        val futures = ArrayList<Future<ByteArray>>()
        fun submit(c: Crop) {
            val px = c.pixels!!
            inFlight.acquire()
            futures.add(pool.submit(Callable {
                try {
                    ops.encodeWebp(px, c.w, c.h, quality)
                } finally {
                    inFlight.release()
                }
            }))
        }

        val crops: List<Crop>
        if (p.cached) {
            crops = p.crops
            for (c in crops) {
                checkCancelled()
                submit(c)
            }
        } else {
            val fresh = ArrayList<Crop>()
            walk(p.plan, p.freeze) { c ->
                fresh.add(c)
                submit(c)
                c.pixels = null // the encode task holds its own reference
            }
            crops = fresh
        }

        val frames = ArrayList<WebpMuxer.Frame>(crops.size)
        for ((i, c) in crops.withIndex()) {
            checkCancelled()
            frames.add(WebpMuxer.Frame(c.x, c.y, c.w, c.h, c.durationMs, futures[i].get(), c.blend))
        }
        return WebpMuxer.mux(opts.size, opts.size, frames)
    }

    /**
     * Decodes the GIF and emits one crop per visible change. Deterministic, so repeated
     * walks over the same plan produce the same crops. Returns the first rendered frame.
     */
    private fun walk(plan: List<PlannedFrame>, freeze: Int, emit: (Crop) -> Unit): IntArray {
        val size = opts.size
        var shown = IntArray(size * size) // what the viewer sees after the previous frame
        var cur = IntArray(size * size)
        var first: IntArray? = null
        var last: Crop? = null
        var emitted = 0
        var planIdx = 0
        gif.decode { i, canvas ->
            checkCancelled()
            val pf = plan[planIdx]
            if (i < pf.sourceIndex) return@decode true
            planIdx++
            ops.render(canvas, gif.width, gif.height, cur)
            for (k in cur.indices) if ((cur[k] ushr 24) == 0) cur[k] = 0 // one kind of "transparent"
            if (first == null) {
                first = cur.copyOf()
                val c = Crop(0, 0, size, size, pf.durationMs, cur.copyOf(), false)
                emit(c)
                emitted++
                last = c
            } else {
                if (freeze > 0) freezeNoise(shown, cur, size, freeze)
                val r = diffRect(shown, cur, size, size)
                if (r == null) {
                    last!!.durationMs += pf.durationMs
                } else {
                    val blend = canBlend(shown, cur, size, r)
                    val px = crop(cur, size, r)
                    if (blend) {
                        // unchanged pixels become transparent and let the previous frame show through
                        val old = crop(shown, size, r)
                        for (k in px.indices) if (px[k] == old[k]) px[k] = 0
                    }
                    val c = Crop(r[0], r[1], r[2], r[3], pf.durationMs, px, blend)
                    emit(c)
                    emitted++
                    last = c
                }
            }
            val t = shown
            shown = cur
            cur = t
            planIdx < plan.size
        }
        val firstFrame = first ?: throw GifFormatException("GIF has no decodable frames")

        // WhatsApp only takes animated stickers with at least 2 frames. A still GIF gets a
        // second, invisible 2x2 update so it still counts as animated.
        val only = last
        if (emitted == 1 && only != null) {
            val total = maxOf(only.durationMs, 2 * Timeline.MIN_FRAME_MS)
            only.durationMs = total / 2
            emit(Crop(0, 0, 2, 2, total - total / 2, crop(firstFrame, size, intArrayOf(0, 0, 2, 2)), false))
        }
        return firstFrame
    }

    private fun checkCancelled() {
        if (isCancelled()) throw CancelledException()
    }

    companion object {
        const val Q_MAX = 90
        /** Without noise freezing: below this quality, frames get dropped instead. */
        const val Q_KEEP = 25

        /** Picture first: without any freezing, as long as quality stays at least this high. */
        const val Q_CLEAN = 60
        const val Q_FLOOR = 5
        /**
         * (freeze threshold, lowest acceptable quality) tried in order at each frame rate.
         * The threshold is the mean per-channel change (0..255) a block ([blockSize]) needs to
         * count as real motion.
         */
        val FREEZE_LEVELS = listOf(10 to 40, 14 to 34, 18 to 28)

        /** Picture first: below this frame rate, stronger freezing is allowed again. */
        const val PICTURE_MIN_FPS = 15

        /** Picture first: the highest frame rate that may use the stronger freeze levels. */
        const val STRONG_MAX_FPS = 20

        /** Side of the freeze blocks: 16 px on a full-size sticker, 8 px on small ones (about 3% of the side either way). */
        fun blockSize(size: Int) = if (size >= 320) 16 else 8

        /**
         * Blocks of [cur] whose average change against [shown] stays at or below [threshold]
         * are replaced by what's already shown. Changed blocks grow by one block in every
         * direction so moving edges don't leave seams.
         */
        fun freezeNoise(shown: IntArray, cur: IntArray, size: Int, threshold: Int) {
            val B = blockSize(size)
            val nb = (size + B - 1) / B
            val sum = LongArray(nb * nb)
            for (y in 0 until size) {
                val row = y * size
                val by = (y / B) * nb
                for (x in 0 until size) {
                    val a = shown[row + x]
                    val b = cur[row + x]
                    if (a == b) continue
                    val d = maxOf(
                        Math.abs((a ushr 24) - (b ushr 24)),
                        Math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)),
                        Math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)),
                        Math.abs((a and 0xFF) - (b and 0xFF)),
                    )
                    sum[by + x / B] += d.toLong()
                }
            }
            val changed = BooleanArray(nb * nb)
            for (i in sum.indices) {
                val bx = i % nb
                val by = i / nb
                val area = minOf(B, size - bx * B) * minOf(B, size - by * B)
                changed[i] = sum[i] > threshold.toLong() * area
            }
            val grown = changed.copyOf()
            for (by in 0 until nb) for (bx in 0 until nb) if (changed[by * nb + bx]) {
                if (bx > 0) grown[by * nb + bx - 1] = true
                if (bx < nb - 1) grown[by * nb + bx + 1] = true
                if (by > 0) grown[(by - 1) * nb + bx] = true
                if (by < nb - 1) grown[(by + 1) * nb + bx] = true
            }
            for (by in 0 until nb) for (bx in 0 until nb) {
                if (grown[by * nb + bx]) continue
                val x0 = bx * B
                val w = minOf(B, size - x0)
                for (y in by * B until minOf(size, by * B + B)) System.arraycopy(shown, y * size + x0, cur, y * size + x0, w)
            }
        }

        /**
         * Blending reproduces the frame exactly when every changed pixel is either fully
         * opaque or lands on a fully transparent one.
         */
        fun canBlend(shown: IntArray, cur: IntArray, size: Int, r: IntArray): Boolean {
            val (x0, y0, w, h) = r
            for (y in y0 until y0 + h) {
                val row = y * size
                for (x in x0 until x0 + w) {
                    val a = shown[row + x]
                    val b = cur[row + x]
                    if (a == b) continue
                    if ((b ushr 24) != 0xFF && (a ushr 24) != 0) return false
                }
            }
            return true
        }

        /** Bounding box of pixels that differ, with x/y rounded down to even (WebP requirement). */
        fun diffRect(a: IntArray, b: IntArray, w: Int, h: Int): IntArray? {
            var minX = w
            var minY = -1
            var maxX = -1
            var maxY = -1
            for (y in 0 until h) {
                val base = y * w
                var x = 0
                while (x < w && a[base + x] == b[base + x]) x++
                if (x == w) continue
                var x2 = w - 1
                while (a[base + x2] == b[base + x2]) x2--
                if (minY < 0) minY = y
                maxY = y
                if (x < minX) minX = x
                if (x2 > maxX) maxX = x2
            }
            if (minY < 0) return null
            val x0 = minX and 1.inv()
            val y0 = minY and 1.inv()
            return intArrayOf(x0, y0, maxX - x0 + 1, maxY - y0 + 1)
        }

        fun crop(src: IntArray, stride: Int, r: IntArray): IntArray {
            val (x, y, w, h) = r
            val out = IntArray(w * h)
            for (row in 0 until h) System.arraycopy(src, (y + row) * stride + x, out, row * w, w)
            return out
        }
    }
}
