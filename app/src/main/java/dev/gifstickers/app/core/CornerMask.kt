package dev.gifstickers.app.core

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Rounded corners, applied straight to the rendered ARGB pixels (not premultiplied): only the
 * pixels in the four corner boxes are touched, their alpha scaled by how much of each pixel
 * lies inside the rounded shape (4 x 4 samples per pixel, so the edge is smooth).
 *
 * The shape is the whole square when there's a background colour, else the GIF's part of it.
 */
class CornerMask private constructor(private val index: IntArray, private val coverage: IntArray) {

    /** Pixels touched; for tests. */
    val size: Int get() = index.size

    fun apply(px: IntArray) {
        for (k in index.indices) {
            val i = index[k]
            val p = px[i]
            val a = ((p ushr 24) * coverage[k] + 127) / 255
            px[i] = if (a == 0) 0 else (a shl 24) or (p and 0xFFFFFF)
        }
    }

    companion object {
        /** Corner radius as a share of the shape's shorter side. */
        const val RADIUS = 0.1f

        /** Null when [framing] isn't rounded. [size] is the output square's side in pixels. */
        fun of(framing: Framing, size: Int): CornerMask? {
            if (!framing.rounded) return null
            val s = size.toFloat()
            val whole = (framing.background ushr 24) > 0
            val l = if (whole) 0f else max(0f, framing.left * s)
            val t = if (whole) 0f else max(0f, framing.top * s)
            val r = if (whole) s else min(s, framing.right * s)
            val b = if (whole) s else min(s, framing.bottom * s)
            if (r - l < 2f || b - t < 2f) return null
            return build(l, t, r, b, RADIUS * min(r - l, b - t), size)
        }

        fun build(l: Float, t: Float, r: Float, b: Float, radius: Float, size: Int): CornerMask {
            val idx = ArrayList<Int>()
            val cov = ArrayList<Int>()
            // circle centres of the four corners, and the box each corner owns
            val corners = listOf(
                floatArrayOf(l + radius, t + radius, l, t),
                floatArrayOf(r - radius, t + radius, r - radius, t),
                floatArrayOf(l + radius, b - radius, l, b - radius),
                floatArrayOf(r - radius, b - radius, r - radius, b - radius),
            )
            for (c in corners) {
                val cx = c[0]
                val cy = c[1]
                val x0 = max(0, floor(c[2]).toInt())
                val y0 = max(0, floor(c[3]).toInt())
                val x1 = min(size, ceil(c[2] + radius).toInt())
                val y1 = min(size, ceil(c[3] + radius).toInt())
                for (y in y0 until y1) for (x in x0 until x1) {
                    var inside = 0
                    for (sy in 0 until 4) for (sx in 0 until 4) {
                        val px = x + (sx + 0.5f) / 4
                        val py = y + (sy + 0.5f) / 4
                        if (px < l || px > r || py < t || py > b) continue
                        // only the part of the box beyond the circle centre is curved
                        val dx = if ((px < cx) == (cx < (l + r) / 2)) px - cx else 0f
                        val dy = if ((py < cy) == (cy < (t + b) / 2)) py - cy else 0f
                        if (dx * dx + dy * dy <= radius * radius) inside++
                    }
                    val k = (inside * 255 + 8) / 16
                    if (k < 255) {
                        idx.add(y * size + x)
                        cov.add(k)
                    }
                }
            }
            return CornerMask(idx.toIntArray(), cov.toIntArray())
        }
    }
}
