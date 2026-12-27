package dev.gifstickers.app.core

/**
 * Builds one palette for the whole animation (median cut + a little k-means) and maps
 * pixels to it. One shared palette means static parts of the image get the same index in
 * every frame, which keeps frame diffs small and avoids colour flicker.
 */
class Histogram {
    // 6 bits per channel; per bin: pixel count and channel sums (so palette colours are exact means).
    internal val count = IntArray(BINS)
    internal val sumR = LongArray(BINS)
    internal val sumG = LongArray(BINS)
    internal val sumB = LongArray(BINS)

    /** Adds the opaque pixels of an ARGB frame (alpha < 128 counts as transparent). */
    fun add(frame: IntArray) {
        for (p in frame) {
            if ((p ushr 24) < 128) continue
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val k = key(r, g, b)
            count[k]++
            sumR[k] += r.toLong()
            sumG[k] += g.toLong()
            sumB[k] += b.toLong()
        }
    }

    /** Palette of at most [maxColors] RGB colours (0xRRGGBB). */
    fun palette(maxColors: Int): IntArray {
        // used bins and their mean colours
        var n = 0
        for (c in count) if (c > 0) n++
        if (n == 0) return intArrayOf(0)
        val br = IntArray(n)
        val bg = IntArray(n)
        val bb = IntArray(n)
        val bw = IntArray(n)
        var j = 0
        for (k in 0 until BINS) {
            val c = count[k]
            if (c == 0) continue
            br[j] = (sumR[k] / c).toInt()
            bg[j] = (sumG[k] / c).toInt()
            bb[j] = (sumB[k] / c).toInt()
            bw[j] = c
            j++
        }
        if (n <= maxColors) return IntArray(n) { (br[it] shl 16) or (bg[it] shl 8) or bb[it] }

        // --- median cut ---
        class Box(val idx: IntArray) {
            var weight = 0L
            var axis = 0
            var range = 0
            init {
                var rMin = 255; var rMax = 0; var gMin = 255; var gMax = 0; var bMin = 255; var bMax = 0
                for (i in idx) {
                    weight += bw[i]
                    rMin = minOf(rMin, br[i]); rMax = maxOf(rMax, br[i])
                    gMin = minOf(gMin, bg[i]); gMax = maxOf(gMax, bg[i])
                    bMin = minOf(bMin, bb[i]); bMax = maxOf(bMax, bb[i])
                }
                val rr = rMax - rMin; val gr = gMax - gMin; val brr = bMax - bMin
                // green is weighted a bit more: the eye is more sensitive to it
                range = maxOf(rr * 3, gr * 4, brr * 2)
                axis = when (range) { rr * 3 -> 0; gr * 4 -> 1; else -> 2 }
            }
            val score: Double get() = if (idx.size < 2) -1.0 else range.toDouble() * Math.sqrt(weight.toDouble())
        }
        val boxes = ArrayList<Box>()
        boxes.add(Box(IntArray(n) { it }))
        while (boxes.size < maxColors) {
            var best = -1
            var bestScore = 0.0
            for ((i, b) in boxes.withIndex()) if (b.score > bestScore) { bestScore = b.score; best = i }
            if (best < 0) break
            val box = boxes.removeAt(best)
            val ch = when (box.axis) { 0 -> br; 1 -> bg; else -> bb }
            val sorted = box.idx.sortedBy { ch[it] }
            var acc = 0L
            var cut = 1
            for ((i, b) in sorted.withIndex()) {
                acc += bw[b]
                if (acc * 2 >= box.weight) { cut = (i + 1).coerceIn(1, sorted.size - 1); break }
            }
            boxes.add(Box(sorted.subList(0, cut).toIntArray()))
            boxes.add(Box(sorted.subList(cut, sorted.size).toIntArray()))
        }
        val pr = DoubleArray(boxes.size)
        val pg = DoubleArray(boxes.size)
        val pb = DoubleArray(boxes.size)
        for ((i, box) in boxes.withIndex()) {
            var w = 0.0; var r = 0.0; var g = 0.0; var b = 0.0
            for (k in box.idx) { w += bw[k]; r += br[k].toDouble() * bw[k]; g += bg[k].toDouble() * bw[k]; b += bb[k].toDouble() * bw[k] }
            pr[i] = r / w; pg[i] = g / w; pb[i] = b / w
        }

        // --- k-means refinement (skipped for very colourful inputs to stay fast) ---
        val m = boxes.size
        val iterations = if (n > 80_000) 1 else 3
        val assign = IntArray(n)
        repeat(iterations) {
            val sw = DoubleArray(m); val sr = DoubleArray(m); val sg = DoubleArray(m); val sb = DoubleArray(m)
            for (i in 0 until n) {
                var bi = 0
                var bd = Double.MAX_VALUE
                for (c in 0 until m) {
                    val dr = br[i] - pr[c]; val dg = bg[i] - pg[c]; val db = bb[i] - pb[c]
                    val d = 3 * dr * dr + 4 * dg * dg + 2 * db * db
                    if (d < bd) { bd = d; bi = c }
                }
                assign[i] = bi
                sw[bi] += bw[i].toDouble(); sr[bi] += br[i].toDouble() * bw[i]; sg[bi] += bg[i].toDouble() * bw[i]; sb[bi] += bb[i].toDouble() * bw[i]
            }
            for (c in 0 until m) if (sw[c] > 0) { pr[c] = sr[c] / sw[c]; pg[c] = sg[c] / sw[c]; pb[c] = sb[c] / sw[c] }
        }
        return IntArray(m) {
            (Math.round(pr[it]).toInt().coerceIn(0, 255) shl 16) or
                (Math.round(pg[it]).toInt().coerceIn(0, 255) shl 8) or Math.round(pb[it]).toInt().coerceIn(0, 255)
        }
    }

    companion object {
        const val BINS = 1 shl 18
        fun key(r: Int, g: Int, b: Int) = ((r shr 2) shl 12) or ((g shr 2) shl 6) or (b shr 2)
    }
}

/**
 * Maps ARGB pixels to palette indices; alpha < 128 becomes [transparent]. With [dither], a
 * 4x4 ordered (Bayer) pattern is used: it depends only on pixel position, so unchanged areas
 * stay identical between frames (error diffusion would make them crawl).
 */
class ColorMapper(
    private val palette: IntArray,
    val transparent: Int,
    private val dither: Boolean,
    private val hist: Histogram? = null,
) {
    private val lut = IntArray(Histogram.BINS) { -1 }
    private val strength = when {
        palette.size > 128 -> 10
        palette.size > 64 -> 16
        palette.size > 32 -> 22
        else -> 30
    }

    fun map(frame: IntArray, size: Int, out: ByteArray) {
        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) {
                val p = frame[row + x]
                if ((p ushr 24) < 128) {
                    out[row + x] = transparent.toByte()
                    continue
                }
                var r = (p shr 16) and 0xFF
                var g = (p shr 8) and 0xFF
                var b = p and 0xFF
                if (dither) {
                    val o = (BAYER[(y and 3) * 4 + (x and 3)] - 7.5f) * strength / 16f
                    r = (r + o).toInt().coerceIn(0, 255)
                    g = (g + o).toInt().coerceIn(0, 255)
                    b = (b + o).toInt().coerceIn(0, 255)
                }
                out[row + x] = index(r, g, b).toByte()
            }
        }
    }

    private fun index(r: Int, g: Int, b: Int): Int {
        val k = Histogram.key(r, g, b)
        val cached = lut[k]
        if (cached >= 0) return cached
        // nearest palette colour to the bin's mean colour (or its centre for unseen bins)
        val n = hist?.count?.get(k) ?: 0
        val cr = if (n > 0) (hist!!.sumR[k] / n).toInt() else ((k shr 12) shl 2) + 2
        val cg = if (n > 0) (hist!!.sumG[k] / n).toInt() else (((k shr 6) and 63) shl 2) + 2
        val cb = if (n > 0) (hist!!.sumB[k] / n).toInt() else ((k and 63) shl 2) + 2
        var best = 0
        var bd = Int.MAX_VALUE
        for ((i, c) in palette.withIndex()) {
            val dr = cr - ((c shr 16) and 0xFF)
            val dg = cg - ((c shr 8) and 0xFF)
            val db = cb - (c and 0xFF)
            val d = 3 * dr * dr + 4 * dg * dg + 2 * db * db
            if (d < bd) { bd = d; best = i }
        }
        lut[k] = best
        return best
    }

    companion object {
        private val BAYER = intArrayOf(0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5)
    }
}
