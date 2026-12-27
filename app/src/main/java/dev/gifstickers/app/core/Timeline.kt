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
}
