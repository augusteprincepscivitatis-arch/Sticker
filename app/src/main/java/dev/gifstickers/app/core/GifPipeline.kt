package dev.gifstickers.app.core

class GifOptions(
    /** Output side in pixels (square). */
    val size: Int = 512,
    val maxFps: Int = 25,
    /** 0 = no cap. */
    val maxFrames: Int = 70,
    val longMode: LongGifMode = LongGifMode.SPEED_UP,
    /** 0 = no size limit. Otherwise colours (down to 64), then frames, are reduced until the GIF fits. */
    val maxBytes: Int = 0,
    val colors: Int = 256,
    val dither: Boolean = false,
)

class GifResult(
    val gif: ByteArray,
    val size: Int,
    val frames: Int,
    val durationMs: Int,
    /** Palette size actually used (not counting the transparent slot). */
    val colors: Int,
)

/**
 * GIF in, square optimised GIF out: plan frames (10 s, fps cap, frame cap), render each one
 * into the square with [ops], build one palette from all of them, encode with frame diffs.
 * With a size limit, it retries with fewer colours and then fewer frames.
 */
class GifPipeline(
    private val gif: GifDecoder,
    private val ops: ImageOps,
    private val opts: GifOptions = GifOptions(),
    private val onProgress: (String) -> Unit = {},
    private val isCancelled: () -> Boolean = { false },
) {
    fun run(): GifResult {
        val delays = IntArray(gif.frames.size) { gif.frames[it].delayMs }
        var frameCap = opts.maxFrames
        while (true) {
            val plan = Timeline.plan(delays, opts.maxFps, frameCap, opts.longMode)
            onProgress("Analysing ${plan.size} frames")
            val hist = Histogram()
            render(plan) { frame, _ -> hist.add(frame) }

            var colors = opts.colors.coerceIn(2, 256)
            var last: GifResult? = null
            while (true) {
                onProgress("Encoding ${plan.size} frames · $colors colours")
                val r = encode(plan, hist, colors)
                if (opts.maxBytes <= 0 || r.gif.size <= opts.maxBytes) return r
                last = r
                // below 64 colours banding gets ugly; drop frames instead
                if (colors <= minOf(64, opts.colors)) break
                colors /= 2
            }
            val l = last!!
            if (plan.size <= 2) return l // can't shrink further; hand back the smallest we got
            val ratio = opts.maxBytes.toDouble() / l.gif.size
            frameCap = (plan.size * ratio * 0.9).toInt().coerceIn(2, plan.size - 1)
            onProgress("Too big, trying $frameCap frames")
        }
    }

    private fun encode(plan: List<PlannedFrame>, hist: Histogram, colors: Int): GifResult {
        // one slot stays free for transparency
        val palette = hist.palette(minOf(colors, 256) - 1)
        val writer = GifWriter(opts.size, palette)
        val mapper = ColorMapper(palette, writer.transparent, opts.dither, hist)
        render(plan) { frame, pf ->
            val idx = ByteArray(opts.size * opts.size)
            mapper.map(frame, opts.size, idx)
            writer.add(idx, pf.durationMs)
        }
        val bytes = writer.finish()
        return GifResult(bytes, opts.size, writer.frameCount, plan.sumOf { it.durationMs }, palette.size)
    }

    /** Decodes the GIF and renders each planned frame into the square. */
    private fun render(plan: List<PlannedFrame>, use: (IntArray, PlannedFrame) -> Unit) {
        val out = IntArray(opts.size * opts.size)
        var k = 0
        gif.decode { i, canvas ->
            if (isCancelled()) throw CancelledException()
            if (i < plan[k].sourceIndex) return@decode true
            ops.render(canvas, gif.width, gif.height, out)
            use(out, plan[k])
            k++
            k < plan.size
        }
    }
}
