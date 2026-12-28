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

class PipelineOptions(
    val maxBytes: Int = 500 * 1024,
    /** Target frame rate. Only lowered when nothing else gets the sticker under [maxBytes]. */
    val fps: Int = 25,
    val longMode: LongGifMode = LongGifMode.SPEED_UP,
    /** Freeze picture areas that only shimmer (GIF dither, camera noise) so real motion gets the bytes. */
    val freezeNoise: Boolean = true,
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
    /** The frame plan that produced this result (before identical frames were merged). */
    val plan: List<PlannedFrame>,
)

class CancelledException : Exception("Cancelled")

class StickerTooBigException(message: String) : Exception(message)

/**
 * GIF in, WhatsApp sticker out: 512 x 512 animated WebP, at most 10 s, at most 500 KB.
 *
 * What makes it smooth, learned from measuring real stickers:
 * 1. Steady timing: frames are resampled to a constant rate ([Timeline.steady]).
 * 2. The frame rate is the last thing to give up. Detail goes first: quality drops, and
 *    picture areas that only shimmer are frozen in 16 x 16 blocks, so the bytes go to the
 *    parts that really move.
 * 3. Each frame stores only the rectangle that changed; when it can, it is alpha-blended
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
        // Frame steps to try, finest first: the target rate, or the source's own rhythm if
        // that's slower; then fallbacks, only used when nothing else fits.
        val base = maxOf(1000.0 / opts.fps, Timeline.sourceStepMs(delays, opts.longMode))
        val ladder = listOf(base) + listOf(20, 15, 12, 10, 8, 6).map { 1000.0 / it }.filter { it > base * 1.05 }
        val pool = Executors.newFixedThreadPool(opts.threads)
        try {
            for ((step, stepMs) in ladder.withIndex()) {
                val plan = Timeline.steady(delays, stepMs, opts.longMode)
                val fps = Math.round(1000.0 / stepMs).toInt()
                val lastStep = step == ladder.size - 1

                // Cartoon-like GIFs usually fit untouched at high quality: try that first.
                if (step == 0) {
                    onProgress("$fps fps · quality $Q_MAX")
                    val exact = prepare(plan, 0)
                    val b = encodePass(exact, Q_MAX, pool)
                    if (b.size <= opts.maxBytes) return result(exact, b, Q_MAX, fps)
                }

                // Give up detail before frames: stronger noise freezing, then lower quality.
                // Find the gentlest freeze level that fits at its quality floor, then search
                // for the best quality at that level.
                val levels = if (!opts.freezeNoise) listOf(0 to (if (lastStep) Q_FLOOR else Q_KEEP))
                else FREEZE_LEVELS.mapIndexed { j, lv -> if (lastStep && j == FREEZE_LEVELS.size - 1) lv.first to Q_FLOOR else lv }
                var found: Triple<Prepared, Int, ByteArray>? = null
                for ((freeze, floor) in levels) {
                    val p = prepare(plan, freeze)
                    onProgress("$fps fps · smoothing ${freeze} · quality $floor")
                    val b = encodePass(p, floor, pool)
                    if (b.size <= opts.maxBytes) {
                        found = Triple(p, floor, b)
                        break
                    }
                }
                val (p, floor, low) = found ?: continue // nothing fits at this rate: fewer frames per second
                var lo = floor
                var loBytes = low
                var hi = Q_MAX + 1
                while (hi - lo > 4) {
                    val mid = (lo + hi) / 2
                    onProgress("$fps fps · quality $mid")
                    val b = encodePass(p, mid, pool)
                    if (b.size <= opts.maxBytes) {
                        lo = mid
                        loBytes = b
                    } else {
                        hi = mid
                    }
                }
                return result(p, loBytes, lo, fps)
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
        const val Q_FLOOR = 5
        /**
         * (freeze threshold, lowest acceptable quality) tried in order at each frame rate.
         * The threshold is the mean per-channel change (0..255) a 16 x 16 block needs to count
         * as real motion.
         */
        val FREEZE_LEVELS = listOf(10 to 40, 14 to 34, 18 to 28)
        private const val B = 16

        /**
         * Blocks of [cur] whose average change against [shown] stays at or below [threshold]
         * are replaced by what's already shown. Changed blocks grow by one block in every
         * direction so moving edges don't leave seams.
         */
        fun freezeNoise(shown: IntArray, cur: IntArray, size: Int, threshold: Int) {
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
