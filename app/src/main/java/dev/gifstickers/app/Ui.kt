package dev.gifstickers.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.icu.text.BreakIterator
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

// The UI is built in code on plain framework widgets: no layouts to inflate, no AndroidX.

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

fun Context.themeColor(attr: Int): Int {
    val tv = TypedValue()
    theme.resolveAttribute(attr, tv, true)
    return if (tv.resourceId != 0) getColor(tv.resourceId) else tv.data
}

fun Context.toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

fun Context.label(text: String, sizeSp: Float = 15f, bold: Boolean = false, secondary: Boolean = false) =
    TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        if (secondary) setTextColor(themeColor(android.R.attr.textColorSecondary))
    }

fun Context.vertical(padding: Int = 0) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(padding, padding, padding, padding)
}

fun Context.horizontal() = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

fun weighted(weight: Float = 1f) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)

fun Context.roundedBackground(alpha: Int = 0x18, radiusDp: Int = 14) = GradientDrawable().apply {
    val base = themeColor(android.R.attr.textColorPrimary)
    setColor((alpha shl 24) or (base and 0x00FFFFFF))
    cornerRadius = dp(radiusDp).toFloat()
}

fun formatSize(bytes: Int): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes + 512) / 1024} KB"
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

fun formatSeconds(ms: Int): String = String.format(Locale.US, "%.1f s", ms / 1000.0)

/** Text input dialog. */
fun Activity.prompt(title: String, initial: String, hint: String = "", onOk: (String) -> Unit) {
    val input = EditText(this).apply {
        setText(initial)
        this.hint = hint
        setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        setSelection(text.length)
    }
    val box = FrameLayout(this).apply {
        setPadding(dp(20), dp(8), dp(20), 0)
        addView(input)
    }
    AlertDialog.Builder(this)
        .setTitle(title)
        .setView(box)
        .setPositiveButton(android.R.string.ok) { _, _ -> onOk(input.text.toString()) }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

object Emoji {
    /** Splits text into up to 3 emoji (grapheme clusters), ignoring spaces and commas. */
    fun split(text: String): List<String> {
        val out = ArrayList<String>()
        val bi = BreakIterator.getCharacterInstance()
        bi.setText(text)
        var start = bi.first()
        var end = bi.next()
        while (end != BreakIterator.DONE && out.size < 3) {
            val g = text.substring(start, end)
            if (g.isNotBlank() && g != ",") out.add(g)
            start = end
            end = bi.next()
        }
        return out
    }
}

/** Checkerboard for showing transparency. */
fun checkerShader(context: Context): Shader {
    val t = context.dp(8)
    val bmp = Bitmap.createBitmap(2 * t, 2 * t, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    c.drawColor(0xFFFFFFFF.toInt())
    val p = Paint().apply { color = 0xFFDCDCDC.toInt() }
    c.drawRect(0f, 0f, t.toFloat(), t.toFloat(), p)
    c.drawRect(t.toFloat(), t.toFloat(), 2f * t, 2f * t, p)
    return BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
}

/** Dims the buttons that aren't [chosen], like a simple segmented control. */
fun <K> highlight(buttons: Map<K, android.widget.Button>, chosen: K?) {
    for ((k, b) in buttons) b.alpha = if (k == chosen) 1f else 0.5f
}

fun View.visibleIf(show: Boolean) {
    visibility = if (show) View.VISIBLE else View.GONE
}

/** One square grid cell: animated preview plus a size caption. Holds its own views. */
class ResultCell(context: Context) : FrameLayout(context) {
    val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        val p = context.dp(6)
        setPadding(p, p, p, p)
    }
    val caption = context.label("", 11f, secondary = true).apply {
        setPadding(context.dp(6), context.dp(2), context.dp(8), context.dp(4))
    }

    init {
        background = context.roundedBackground(0x10)
        addView(image, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(caption, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec) // as tall as wide
    }
}

/** Decodes previews off the main thread and keeps them animating. Main-thread API. */
object Previews {
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val cache = LruCache<String, Drawable>(48)
    /** Which file each ImageView should currently show; guards against recycled views. */
    private val wanted = WeakHashMap<ImageView, String>()

    fun load(view: ImageView, file: File, sizePx: Int) {
        val key = file.absolutePath + "@" + file.lastModified()
        wanted[view] = key
        cache.get(key)?.let {
            show(view, it)
            return
        }
        view.setImageDrawable(null)
        pool.execute {
            val d = try {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    val s = minOf(1f, sizePx.toFloat() / maxOf(1, info.size.width))
                    decoder.setTargetSize(maxOf(1, (info.size.width * s).roundToInt()), maxOf(1, (info.size.height * s).roundToInt()))
                }
            } catch (_: Exception) {
                null
            }
            if (d != null) {
                main.post {
                    cache.put(key, d)
                    if (wanted[view] == key) show(view, d)
                }
            }
        }
    }

    private fun show(view: ImageView, d: Drawable) {
        view.setImageDrawable(d)
        (d as? AnimatedImageDrawable)?.start()
    }
}
