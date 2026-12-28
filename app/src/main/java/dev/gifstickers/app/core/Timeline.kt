package dev.gifstickers.app.core

import kotlin.math.roundToInt

/** One frame of the output animation: which source frame to show, when, and for how long. */
data class PlannedFrame(val sourceIndex: Int, val startMs: Int, val durationMs: Int)

enum class LongGifMode { SPEED_UP, CUT }

/**
 * Decides which source frames make it into the sticker and how long each one stays up.
 *
 * WhatsApp's rules (from its official sticker sample app): total animation <= 10 s and every
 * frame >= 8 ms. On top of that we cap the frame rate and, optionally, the frame count, because
 * every frame costs bytes out of the 500 KB budget.
 */
object Timeline {
    const val MAX_TOTAL_MS = 10_000
    const val MIN_FRAME_MS = 8

    /**
     * @param delaysMs per-frame delays of the source (already normalised by the decoder)
     * @param maxFps frame-rate cap; frames are sampled on a time grid of 1000/maxFps ms
     * @param maxFrames hard cap on output frames, 0 = no cap
     */
    fun plan(
        delaysMs: IntArray,
        maxFps: Int,
        maxFrames: Int,
        longMode: LongGifMode,
        maxTotalMs: Int = MAX_TOTAL_MS,
    ): List<PlannedFrame> {
        require(delaysMs.isNotEmpty())
        val n = delaysMs.size
        val sourceStarts = DoubleArray(n)
        var t = 0.0
        for (i in 0 until n) {
            sourceStarts[i] = t
            t += delaysMs[i].coerceAtLeast(1)
        }
        val sourceTotal = t

        // 1. Fit into the 10 second limit.
        val starts: DoubleArray
        val total: Double
        if (sourceTotal <= maxTotalMs) {
            starts = sourceStarts
            total = sourceTotal
        } else if (longMode == LongGifMode.SPEED_UP) {
            val f = maxTotalMs / sourceTotal
            starts = DoubleArray(n) { sourceStarts[it] * f }
            total = maxTotalMs.toDouble()
        } else {
            val keep = sourceStarts.count { it < maxTotalMs }
            starts = sourceStarts.copyOf(keep)
            total = maxTotalMs.toDouble()
        }
        val count = starts.size

        // 2. Sample the timeline on a grid. A source frame is kept if it is the one on screen
        // at some grid point, and kept frames keep their original start time, so GIFs that are
        // already slower than the cap come through untouched.
        var interval = 1000.0 / maxFps.coerceIn(1, 100)
        if (maxFrames > 0) interval = maxOf(interval, total / maxFrames)
        val chosen = ArrayList<Int>()
        var src = 0
        var g = 0
        while (true) {
            val gt = g * interval
            if (gt >= total) break
            if (maxFrames > 0 && chosen.size >= maxFrames) break
            while (src + 1 < count && starts[src + 1] <= gt) src++
            if (chosen.isEmpty() || chosen.last() != src) chosen.add(src)
            g++
        }

        // 3. Integer timings; durations are gaps between kept starts.
        val totalMs = minOf(total.roundToInt(), maxTotalMs)
        val out = ArrayList<PlannedFrame>(chosen.size)
        for ((k, s) in chosen.withIndex()) {
            val start = starts[s].roundToInt()
            val end = if (k + 1 < chosen.size) starts[chosen[k + 1]].roundToInt() else totalMs
            out.add(PlannedFrame(s, start, end - start))
        }

        // 4. Enforce the 8 ms minimum by folding too-short frames into their predecessor.
        // The first frame always stays (WhatsApp rests on it after the loop).
        val merged = ArrayList<PlannedFrame>(out.size)
        for (f in out) {
            if (merged.isNotEmpty() && f.durationMs < MIN_FRAME_MS) {
                val last = merged.removeAt(merged.size - 1)
                merged.add(last.copy(durationMs = last.durationMs + f.durationMs))
            } else {
                merged.add(f)
            }
        }
        if (merged.size >= 2 && merged[0].durationMs < MIN_FRAME_MS) {
            val a = merged.removeAt(0)
            val b = merged.removeAt(0)
            merged.add(0, a.copy(durationMs = a.durationMs + b.durationMs))
        }
        return merged
    }

    /**
     * The source's typical frame step on the output clock: the mean delay of its moving part
     * (holds longer than twice the median don't count), after any speed-up. A 30/40 ms GIF
     * comes out at 35 ms, about 28 fps.
     */
    fun activeStepMs(delaysMs: IntArray, longMode: LongGifMode, maxTotalMs: Int = MAX_TOTAL_MS): Double {
        val d = delaysMs.map { it.coerceAtLeast(1) }
        val total = d.sumOf { it.toLong() }.toDouble()
        val speed = if (total > maxTotalMs && longMode == LongGifMode.SPEED_UP) maxTotalMs / total else 1.0
        val median = d.sorted()[d.size / 2]
        val moving = d.filter { it <= 2 * median }
        return moving.average() * speed
    }

    /**
     * The source's own timing, every frame (within the 10 s limit): for GIFs that are no faster
     * than the target rate. Resampling them onto a grid would show some frames twice as long
     * as their neighbours (33/67 ms on a 30 fps grid for a 28 fps GIF).
     */
    fun source(delaysMs: IntArray, longMode: LongGifMode, maxTotalMs: Int = MAX_TOTAL_MS): List<PlannedFrame> =
        plan(delaysMs, 100, 0, longMode, maxTotalMs)

    /**
     * The source's own frame rhythm on the output clock (median delay, after any speed-up).
     * Resampling slower sources at this step keeps their frames evenly spaced; a faster grid
     * would show them alternately for 2 and 3 ticks.
     */
    fun sourceStepMs(delaysMs: IntArray, longMode: LongGifMode, maxTotalMs: Int = MAX_TOTAL_MS): Double {
        val total = delaysMs.sumOf { it.coerceAtLeast(1).toLong() }.toDouble()
        val speed = if (total > maxTotalMs && longMode == LongGifMode.SPEED_UP) maxTotalMs / total else 1.0
        val sorted = delaysMs.sorted()
        return sorted[sorted.size / 2].coerceAtLeast(1) * speed
    }

    /**
     * Constant frame rate: one tick every 1000/fps ms, each showing the source frame that is
     * on screen at that moment. Uneven source timing (30/40/70 ms mixes) comes out perfectly
     * even, which is what makes motion look smooth. Ticks that land on the same source frame
     * merge into one longer frame (a frame the source holds stays held).
     */
    fun steady(
        delaysMs: IntArray,
        stepMs: Double,
        longMode: LongGifMode,
        maxTotalMs: Int = MAX_TOTAL_MS,
    ): List<PlannedFrame> {
        require(delaysMs.isNotEmpty())
        val n = delaysMs.size
        val sourceStarts = DoubleArray(n)
        var t = 0.0
        for (i in 0 until n) {
            sourceStarts[i] = t
            t += delaysMs[i].coerceAtLeast(1)
        }
        val sourceTotal = t
        val speed = if (sourceTotal > maxTotalMs && longMode == LongGifMode.SPEED_UP) maxTotalMs / sourceTotal else 1.0
        val total = minOf(sourceTotal * speed, maxTotalMs.toDouble())
        val step = stepMs.coerceIn(20.0, 1000.0)
        val ticks = maxOf(1, (total / step).roundToInt())
        val totalMs = minOf(total.roundToInt(), maxTotalMs)

        val out = ArrayList<PlannedFrame>()
        var src = 0
        for (k in 0 until ticks) {
            val tt = k * step / speed // tick time on the source's own clock
            while (src + 1 < n && sourceStarts[src + 1] <= tt) src++
            val start = (k * step).roundToInt()
            if (start >= totalMs) break
            if (out.isNotEmpty() && out.last().sourceIndex == src) continue
            if (out.isNotEmpty()) {
                val last = out.removeAt(out.size - 1)
                out.add(last.copy(durationMs = start - last.startMs))
            }
            out.add(PlannedFrame(src, start, 0))
        }
        val last = out.removeAt(out.size - 1)
        out.add(last.copy(durationMs = totalMs - last.startMs))
        // keep every frame >= 8 ms (only the last one can come up short)
        if (out.size >= 2 && out.last().durationMs < MIN_FRAME_MS) {
            val a = out.removeAt(out.size - 1)
            val b = out.removeAt(out.size - 1)
            out.add(b.copy(durationMs = b.durationMs + a.durationMs))
        }
        return out
    }
}
