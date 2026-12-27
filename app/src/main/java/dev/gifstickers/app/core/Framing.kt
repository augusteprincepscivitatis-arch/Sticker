package dev.gifstickers.app.core

/**
 * How the GIF sits inside the square output. The rectangle is where the GIF's full frame
 * lands, in units of the square's side (0..1 is the square itself); it can reach past the
 * edges (cropped) or stop short of them (padded with [background]).
 */
data class Framing(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** ARGB fill for parts of the square the GIF doesn't cover; 0 = transparent. */
    val background: Int = 0,
    val rounded: Boolean = false,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun moved(dx: Float, dy: Float) = copy(left = left + dx, top = top + dy, right = right + dx, bottom = bottom + dy)

    /** Scales around (cx, cy), in square units, keeping the size within sane limits. */
    fun scaled(factor: Float, cx: Float, cy: Float): Framing {
        val f = factor.coerceIn(0.05f / minOf(width, height), 20f / maxOf(width, height))
        return copy(
            left = cx + (left - cx) * f, top = cy + (top - cy) * f,
            right = cx + (right - cx) * f, bottom = cy + (bottom - cy) * f,
        )
    }

    companion object {
        /** Whole GIF visible, padded on the short side. */
        fun fit(w: Int, h: Int, background: Int = 0, rounded: Boolean = false): Framing {
            val a = w.toFloat() / h
            return if (a >= 1f) Framing(0f, (1 - 1 / a) / 2, 1f, (1 + 1 / a) / 2, background, rounded)
            else Framing((1 - a) / 2, 0f, (1 + a) / 2, 1f, background, rounded)
        }

        /** Square filled, the long side cropped (centred). */
        fun fill(w: Int, h: Int, background: Int = 0, rounded: Boolean = false): Framing {
            val a = w.toFloat() / h
            return if (a >= 1f) Framing((1 - a) / 2, 0f, (1 + a) / 2, 1f, background, rounded)
            else Framing(0f, (1 - 1 / a) / 2, 1f, (1 + 1 / a) / 2, background, rounded)
        }

        /** Squashed or stretched to exactly the square. */
        fun stretch(background: Int = 0, rounded: Boolean = false) = Framing(0f, 0f, 1f, 1f, background, rounded)
    }
}
