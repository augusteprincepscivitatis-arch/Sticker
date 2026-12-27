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
import dev.gifstickers.app.core.ImageOps
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Android implementation of the pipeline's image work.
 * [render] is called from one thread at a time; [encodeWebp] from several at once.
 */
class AndroidImageOps(
    private val fit: FitMode,
    private val rounded: Boolean,
    private val size: Int = 512,
) : ImageOps {

    private val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val outCanvas = Canvas(out)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val maskPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    private var src: Bitmap? = null
    private val steps = ArrayList<Bitmap>()
    private var mask: Bitmap? = null
    private var geometryFor = Rect()
    private val srcRect = Rect()
    private val dstRect = Rect()

    override fun render(src: IntArray, srcWidth: Int, srcHeight: Int, out: IntArray) {
        val sb = this.src?.takeIf { it.width == srcWidth && it.height == srcHeight }
            ?: Bitmap.createBitmap(srcWidth, srcHeight, Bitmap.Config.ARGB_8888).also { this.src = it }
        sb.setPixels(src, 0, srcWidth, 0, 0, srcWidth, srcHeight)

        if (geometryFor.width() != srcWidth || geometryFor.height() != srcHeight) {
            computeGeometry(srcWidth, srcHeight)
            geometryFor.set(0, 0, srcWidth, srcHeight)
            mask = if (rounded) buildMask() else null
        }

        this.out.eraseColor(Color.TRANSPARENT)
        drawScaled(sb)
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

    private fun computeGeometry(w: Int, h: Int) {
        if (fit == FitMode.FIT) {
            val s = min(size.toFloat() / w, size.toFloat() / h)
            val dw = max(1, (w * s).roundToInt())
            val dh = max(1, (h * s).roundToInt())
            srcRect.set(0, 0, w, h)
            dstRect.set((size - dw) / 2, (size - dh) / 2, (size - dw) / 2 + dw, (size - dh) / 2 + dh)
        } else {
            val s = max(size.toFloat() / w, size.toFloat() / h)
            val cw = min(w, max(1, (size / s).roundToInt()))
            val ch = min(h, max(1, (size / s).roundToInt()))
            srcRect.set((w - cw) / 2, (h - ch) / 2, (w - cw) / 2 + cw, (h - ch) / 2 + ch)
            dstRect.set(0, 0, size, size)
        }
        for (b in steps) b.recycle()
        steps.clear()
    }

    /** Scales in halving steps first, so big GIFs don't alias when shrunk to 512. */
    private fun drawScaled(sb: Bitmap) {
        var cur = sb
        val curRect = Rect(srcRect)
        var level = 0
        while (curRect.width() > 2 * dstRect.width() || curRect.height() > 2 * dstRect.height()) {
            val hw = max(1, curRect.width() / 2)
            val hh = max(1, curRect.height() / 2)
            val step = if (level < steps.size) steps[level] else
                Bitmap.createBitmap(hw, hh, Bitmap.Config.ARGB_8888).also { steps.add(it) }
            step.eraseColor(Color.TRANSPARENT)
            Canvas(step).drawBitmap(cur, curRect, Rect(0, 0, hw, hh), paint)
            cur = step
            curRect.set(0, 0, hw, hh)
            level++
        }
        outCanvas.drawBitmap(cur, curRect, dstRect, paint)
    }

    private fun buildMask(): Bitmap {
        val m = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
        val r = 0.09f * min(dstRect.width(), dstRect.height())
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        Canvas(m).drawRoundRect(RectF(dstRect), r, r, p)
        return m
    }
}
