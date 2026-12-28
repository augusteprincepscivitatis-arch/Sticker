package dev.gifstickers.app

import android.content.Context
import dev.gifstickers.app.core.GifOptions
import dev.gifstickers.app.core.LongGifMode
import dev.gifstickers.app.core.PipelineOptions

/** How the editor starts out for a new GIF (the last choice is remembered). */
enum class SquareMode { FIT, FILL, STRETCH }

/** User settings, stored in SharedPreferences. */
class StickerSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    companion object {
        /** WhatsApp's rules for animated stickers. */
        const val OFFICIAL_SIZE = 512
        const val OFFICIAL_KB = 500
        const val MIN_SIZE = 150
        const val MIN_KB = 100
        const val MAX_KB = 1024
    }

    // --- stickers -------------------------------------------------------------------------

    /** Target frame rate of the WebP sticker. */
    var stickerFps: Int
        get() = prefs.getInt("stickerFps", 25)
        set(v) = prefs.edit().putInt("stickerFps", v).apply()

    var freezeNoise: Boolean
        get() = prefs.getBoolean("freezeNoise", true)
        set(v) = prefs.edit().putBoolean("freezeNoise", v).apply()

    /** Keep the frame rate even when that takes strong freezing (blocky patches). */
    var framesFirst: Boolean
        get() = prefs.getBoolean("framesFirst", false)
        set(v) = prefs.edit().putBoolean("framesFirst", v).apply()

    var publisher: String
        get() = prefs.getString("publisher", null)?.takeIf { it.isNotBlank() } ?: "GIF Stickers"
        set(v) = prefs.edit().putString("publisher", v.trim()).apply()

    var defaultEmoji: String
        get() = prefs.getString("emoji", null)?.takeIf { it.isNotBlank() } ?: "\uD83D\uDE00"
        set(v) = prefs.edit().putString("emoji", v.trim()).apply()

    /** The pack new stickers went into last time. */
    var lastPack: String?
        get() = prefs.getString("lastPack", null)
        set(v) = prefs.edit().putString("lastPack", v).apply()

    /** Sticker canvas side. WhatsApp's rule is 512; smaller is smoother and sharper per pixel, shown upscaled. */
    var stickerSize: Int
        get() = prefs.getInt("stickerSize", OFFICIAL_SIZE).coerceIn(MIN_SIZE, OFFICIAL_SIZE)
        set(v) = prefs.edit().putInt("stickerSize", v.coerceIn(MIN_SIZE, OFFICIAL_SIZE)).apply()

    /** Largest sticker file in KB. WhatsApp's rule is 500. */
    var stickerMaxKb: Int
        get() = prefs.getInt("stickerMaxKb", OFFICIAL_KB).coerceIn(MIN_KB, MAX_KB)
        set(v) = prefs.edit().putInt("stickerMaxKb", v.coerceIn(MIN_KB, MAX_KB)).apply()

    fun pipelineOptions() = PipelineOptions(
        fps = stickerFps, longMode = longMode, freezeNoise = freezeNoise, framesFirst = framesFirst,
        size = stickerSize, maxBytes = stickerMaxKb * 1024,
    )

    // --- GIF export ---------------------------------------------------------------------

    /** Output side in pixels. */
    var size: Int
        get() = prefs.getInt("size", 512)
        set(v) = prefs.edit().putInt("size", v).apply()

    var maxFps: Int
        get() = prefs.getInt("maxFps", 25)
        set(v) = prefs.edit().putInt("maxFps", v).apply()

    /** 0 = no cap. */
    var maxFrames: Int
        get() = prefs.getInt("gifMaxFrames", 70)
        set(v) = prefs.edit().putInt("gifMaxFrames", v).apply()

    /** 0 = no limit. */
    var maxKb: Int
        get() = prefs.getInt("gifMaxKb", 0)
        set(v) = prefs.edit().putInt("gifMaxKb", v).apply()

    var colors: Int
        get() = prefs.getInt("colors", 256)
        set(v) = prefs.edit().putInt("colors", v).apply()

    var dither: Boolean
        get() = prefs.getBoolean("dither", false)
        set(v) = prefs.edit().putBoolean("dither", v).apply()

    var longMode: LongGifMode
        get() = enumValue(prefs.getString("longMode", null), LongGifMode.SPEED_UP)
        set(v) = prefs.edit().putString("longMode", v.name).apply()

    // editor defaults
    var lastMode: SquareMode
        get() = enumValue(prefs.getString("lastMode", null), SquareMode.FIT)
        set(v) = prefs.edit().putString("lastMode", v.name).apply()

    var lastBackground: Int
        get() = prefs.getInt("lastBackground", 0)
        set(v) = prefs.edit().putInt("lastBackground", v).apply()

    var lastRounded: Boolean
        get() = prefs.getBoolean("lastRounded", false)
        set(v) = prefs.edit().putBoolean("lastRounded", v).apply()

    fun gifOptions() = GifOptions(
        size = size,
        maxFps = maxFps,
        maxFrames = maxFrames,
        longMode = longMode,
        maxBytes = maxKb * 1024,
        colors = colors,
        dither = dither,
    )

    fun summary(): String = buildString {
        append("${size}×$size GIF · ")
        append(if (maxFrames > 0) "max $maxFrames frames" else "no frame limit")
        append(" · max 10 s · up to $maxFps fps")
        append(if (maxKb > 0) " · under ${formatSize(maxKb * 1024)}" else " · no size limit")
    }

    private inline fun <reified T : Enum<T>> enumValue(name: String?, default: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: default
}
