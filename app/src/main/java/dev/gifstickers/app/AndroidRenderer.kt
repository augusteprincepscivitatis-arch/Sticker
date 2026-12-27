package dev.gifstickers.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import dev.gifstickers.app.core.Framing
import dev.gifstickers.app.core.ImageOps
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.max
import kotlin.math.min

/**
 * Places each GIF frame into the square output as [framing] says, with Android's Canvas.
 * [render] is called from one thread at a time; [encodeWebp] (WebP preview) from several.
 */
class AndroidRenderer(private val framing: Framing, private val size: Int) : ImageOps {

    private val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val outCanvas = Canvas(out)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val dst = RectF(framing.left * size, framing.top * size, framing.right * size, framing.bottom * size)
    private val mask: Bitmap? = if (framing.rounded) buildMask() else null
    private val maskPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    private var src: Bitmap? = null
    private val steps = ArrayList<Bitmap>()

    override fun render(src: IntArray, srcWidth: Int, srcHeight: Int, out: IntArray) {
        val sb = this.src?.takeIf { it.width == srcWidth && it.height == srcHeight }
            ?: Bitmap.createBitmap(srcWidth, srcHeight, Bitmap.Config.ARGB_8888).also {
                this.src = it
                for (b in steps) b.recycle()
                steps.clear()
            }
        sb.setPixels(src, 0, srcWidth, 0, 0, srcWidth, srcHeight)

        this.out.eraseColor(framing.background)
        // Shrink in halving steps first, so big GIFs don't alias when scaled way down.
        var cur = sb
        var level = 0
        while (cur.width / 2 >= dst.width() && cur.height / 2 >= dst.height() && cur.width >= 4 && cur.height >= 4) {
            val hw = cur.width / 2
            val hh = cur.height / 2
            val step = if (level < steps.size) steps[level] else
                Bitmap.createBitmap(hw, hh, Bitmap.Config.ARGB_8888).also { steps.add(it) }
            step.eraseColor(Color.TRANSPARENT)
            Canvas(step).drawBitmap(cur, Rect(0, 0, cur.width, cur.height), Rect(0, 0, hw, hh), paint)
            cur = step
            level++
        }
        outCanvas.drawBitmap(cur, Rect(0, 0, cur.width, cur.height), dst, paint)
        mask?.let { outCanvas.drawBitmap(it, 0f, 0f, maskPaint) }
        this.out.getPixels(out, 0, size, 0, 0, size, size)
    }

    override fun encodeWebp(pixels: IntArray, width: Int, height: Int, quality: Int): ByteArray {
        val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        try {
            val bytes = ByteArrayOutputStream(width * height / 4 + 1024)
            val format = if (Build.VERSION.SDK_INT >= 30) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP // lossy below quality 100 on Android 10
            }
            if (!bmp.compress(format, quality.coerceIn(0, 99), bytes)) throw IOException("WebP encoder failed")
            return bytes.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    /** Rounds the visible shape: the whole square with a background colour, else just the GIF's part. */
    private fun buildMask(): Bitmap {
        val shape = if (Color.alpha(framing.background) > 0) RectF(0f, 0f, size.toFloat(), size.toFloat())
        else RectF(max(0f, dst.left), max(0f, dst.top), min(size.toFloat(), dst.right), min(size.toFloat(), dst.bottom))
        val m = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
        val r = 0.1f * min(shape.width(), shape.height())
        Canvas(m).drawRoundRect(shape, r, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })
        return m
    }
}
