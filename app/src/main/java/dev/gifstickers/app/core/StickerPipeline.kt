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
    val maxFps: Int = 25,
    /** 0 = no fixed cap; frames are only dropped when the size budget demands it. */
    val maxFrames: Int = 0,
    val longMode: LongGifMode = LongGifMode.SPEED_UP,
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
    /** The first frame, size x size ARGB, used for thumbnails and the tray icon. */
    val firstFrame: IntArray,
    /** The frame plan that produced this result (before identical frames were merged). */
    val plan: List<PlannedFrame>,
)

class CancelledException : Exception("Cancelled")

class StickerTooBigException(message: String) : Exception(message)

/**
 * GIF in, WhatsApp-ready animated WebP out.
 *
 * 1. [Timeline] picks frames (10 s limit, fps cap, optional frame cap).
 * 2. Each kept frame is rendered at 512 x 512 and compared with the previous one; only the
 *    changed rectangle is stored (identical frames are merged into their predecessor). That is
 *    the same trick gif2webp uses and it is where most of the size savings come from.
 * 3. Binary search over WebP quality for the best quality that fits [PipelineOptions.maxBytes].
 *    If even low quality is too big, frames are dropped and the search runs again.
 */
class StickerPipeline(
    private val gif: GifDecoder,
    private val ops: ImageOps,
    private val opts: PipelineOptions = PipelineOptions(),
    private val onProgress: (String) -> Unit = {},
    private val isCancelled: () -> Boolean = { false },
) {
    private class Crop(val x: Int, val y: Int, val w: Int, val h: Int, var durationMs: Int, var pixels: IntArray?)

    private class Prepared(val plan: List<PlannedFrame>, val crops: List<Crop>, val cached: Boolean, val firstFrame: IntArray)

    fun run(): PipelineResult {
        val delays = IntArray(gif.frames.size) { gif.frames[it].delayMs }
        var frameCap = opts.maxFrames
        val pool = Executors.newFixedThreadPool(opts.threads)
        try {
            while (true) {
                val plan = Timeline.plan(delays, opts.maxFps, frameCap, opts.longMode)
                val prepared = prepare(plan)
                val n = prepared.crops.size

                onProgress("$n frames · quality $Q_MAX")
                val best = encodePass(prepared, Q_MAX, pool)
                if (best.size <= opts.maxBytes) return result(prepared, best, Q_MAX)

                val minQ = if (plan.size > 12) Q_MIN else Q_FLOOR
                onProgress("$n frames · quality $minQ")
                val low = encodePass(prepared, minQ, pool)
                if (low.size > opts.maxBytes) {
                    if (plan.size <= 2) {
                        throw StickerTooBigException("Can't get this GIF under ${opts.maxBytes / 1024} KB")
                    }
                    // Not even low quality fits: drop frames in proportion to the overshoot.
                    val ratio = opts.maxBytes.toDouble() / low.size
                    frameCap = (plan.size * ratio * 0.9).toInt().coerceIn(2, plan.size - 1)
                    onProgress("Too big, trying $frameCap frames")
                    continue
                }

                var lo = minQ
                var loBytes = low
                var hi = Q_MAX
                while (hi - lo > 4) {
                    val mid = (lo + hi) / 2
                    onProgress("$n frames · quality $mid")
                    val b = encodePass(prepared, mid, pool)
                    if (b.size <= opts.maxBytes) {
                        lo = mid
                        loBytes = b
                    } else {
                        hi = mid
                    }
                }
                return result(prepared, loBytes, lo)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun result(p: Prepared, bytes: ByteArray, quality: Int) = PipelineResult(
        webp = bytes,
        frames = p.crops.size,
        durationMs = p.crops.sumOf { it.durationMs },
        quality = quality,
        firstFrame = p.firstFrame,
        plan = p.plan,
    )

    private fun prepare(plan: List<PlannedFrame>): Prepared {
        val crops = ArrayList<Crop>()
        var pixels = 0L
        var keep = true
        val first = walk(plan) { c ->
            crops.add(c)
            pixels += c.w.toLong() * c.h
            if (keep && pixels > opts.cacheBudgetPixels) {
                keep = false
                for (k in crops) k.pixels = null
            }
            if (!keep) c.pixels = null
        }
        return Prepared(plan, crops, keep, first)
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
            walk(p.plan) { c ->
                fresh.add(c)
                submit(c)
                c.pixels = null // the encode task holds its own reference
            }
            crops = fresh
        }

        val frames = ArrayList<WebpMuxer.Frame>(crops.size)
        for ((i, c) in crops.withIndex()) {
            checkCancelled()
            frames.add(WebpMuxer.Frame(c.x, c.y, c.w, c.h, c.durationMs, futures[i].get()))
        }
        return WebpMuxer.mux(opts.size, opts.size, frames)
    }

    /**
     * Decodes the GIF and emits one crop per visible change. Deterministic, so repeated
     * walks over the same plan produce the same crops. Returns the first rendered frame.
     */
    private fun walk(plan: List<PlannedFrame>, emit: (Crop) -> Unit): IntArray {
        val size = opts.size
        var prev = IntArray(size * size)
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
            val r = if (first == null) null else diffRect(prev, cur, size, size)
            if (first == null) {
                first = cur.copyOf()
                val c = Crop(0, 0, size, size, pf.durationMs, cur.copyOf())
                emit(c)
                emitted++
                last = c
            } else if (r == null) {
                last!!.durationMs += pf.durationMs
            } else {
                val c = Crop(r[0], r[1], r[2], r[3], pf.durationMs, crop(cur, size, r))
                emit(c)
                emitted++
                last = c
            }
            val t = prev
            prev = cur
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
            emit(Crop(0, 0, 2, 2, total - total / 2, crop(firstFrame, size, intArrayOf(0, 0, 2, 2))))
        }
        return firstFrame
    }

    private fun checkCancelled() {
        if (isCancelled()) throw CancelledException()
    }

    companion object {
        const val Q_MAX = 90
        const val Q_MIN = 30
        const val Q_FLOOR = 5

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
