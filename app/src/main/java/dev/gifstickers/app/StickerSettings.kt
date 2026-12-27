package dev.gifstickers.app

import android.content.Context
import dev.gifstickers.app.core.LongGifMode
import dev.gifstickers.app.core.PipelineOptions

enum class FitMode { FIT, CROP }

/** User-tunable optimisation settings, stored in SharedPreferences. */
class StickerSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var maxKb: Int
        get() = prefs.getInt("maxKb", 500)
        set(v) = prefs.edit().putInt("maxKb", v).apply()

    var maxFps: Int
        get() = prefs.getInt("maxFps", 25)
        set(v) = prefs.edit().putInt("maxFps", v).apply()

    /** 0 = no fixed cap (frames only get dropped when the size budget needs it). */
    var maxFrames: Int
        get() = prefs.getInt("maxFrames", 0)
        set(v) = prefs.edit().putInt("maxFrames", v).apply()

    var fit: FitMode
        get() = enumValue(prefs.getString("fit", null), FitMode.FIT)
        set(v) = prefs.edit().putString("fit", v.name).apply()

    var rounded: Boolean
        get() = prefs.getBoolean("rounded", true)
        set(v) = prefs.edit().putBoolean("rounded", v).apply()

    var longMode: LongGifMode
        get() = enumValue(prefs.getString("longMode", null), LongGifMode.SPEED_UP)
        set(v) = prefs.edit().putString("longMode", v.name).apply()

    var publisher: String
        get() = prefs.getString("publisher", null)?.takeIf { it.isNotBlank() } ?: "GIF Stickers"
        set(v) = prefs.edit().putString("publisher", v.trim()).apply()

    var defaultEmoji: String
        get() = prefs.getString("emoji", null)?.takeIf { it.isNotBlank() } ?: "\uD83D\uDE00"
        set(v) = prefs.edit().putString("emoji", v.trim()).apply()

    fun pipelineOptions() = PipelineOptions(
        maxBytes = maxKb * 1024,
        maxFps = maxFps,
        maxFrames = maxFrames,
        longMode = longMode,
    )

    private inline fun <reified T : Enum<T>> enumValue(name: String?, default: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: default
}
