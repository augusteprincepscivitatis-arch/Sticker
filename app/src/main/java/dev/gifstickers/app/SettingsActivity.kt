package dev.gifstickers.app

import android.app.Activity
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import dev.gifstickers.app.core.LongGifMode

class SettingsActivity : Activity() {

    private lateinit var settings: StickerSettings
    private lateinit var publisher: EditText
    private lateinit var emoji: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = StickerSettings(this)
        title = "Settings"
        actionBar?.setDisplayHomeAsUpEnabled(true)

        val col = vertical(dp(20))

        col.section("Size limit", "WhatsApp rejects animated stickers over 500 KB. Lower means faster to send, but blurrier.")
        col.choice(
            listOf("500 KB (WhatsApp maximum)" to 500, "400 KB" to 400, "300 KB" to 300, "200 KB" to 200, "100 KB" to 100),
            settings.maxKb,
        ) { settings.maxKb = it }

        col.section("Frame rate cap", "Frames above this rate are dropped. GIFs that are already slower stay untouched.")
        col.choice(
            listOf("10 fps" to 10, "15 fps" to 15, "20 fps" to 20, "25 fps" to 25, "30 fps" to 30, "50 fps" to 50),
            settings.maxFps,
        ) { settings.maxFps = it }

        col.section(
            "Frame limit",
            "WhatsApp has no frame limit of its own; what counts is the 500 KB. With no fixed limit, frames are " +
                "only dropped when even lower quality can't fit. A fixed limit trades smoothness for sharper frames.",
        )
        col.choice(
            listOf("No fixed limit" to 0, "30 frames" to 30, "50 frames" to 50, "70 frames" to 70, "100 frames" to 100),
            settings.maxFrames,
        ) { settings.maxFrames = it }

        col.section("Shape", "Stickers are always 512×512.")
        col.choice(
            listOf("Fit whole GIF (transparent edges)" to FitMode.FIT, "Crop to fill the square" to FitMode.CROP),
            settings.fit,
        ) { settings.fit = it }

        col.addView(Switch(this).apply {
            text = "Rounded corners"
            isChecked = settings.rounded
            setPadding(0, dp(18), 0, dp(4))
            setOnCheckedChangeListener { _, on -> settings.rounded = on }
        }, matchWrap())

        col.section("GIFs longer than 10 seconds", "WhatsApp's hard limit is 10 seconds.")
        col.choice(
            listOf("Speed up to fit" to LongGifMode.SPEED_UP, "Cut at 10 seconds" to LongGifMode.CUT),
            settings.longMode,
        ) { settings.longMode = it }

        col.section("Default emoji", "WhatsApp uses it to suggest the sticker. You can change it per sticker.")
        emoji = EditText(this).apply {
            setText(settings.defaultEmoji)
            setSingleLine()
        }
        col.addView(emoji, matchWrap())

        col.section("Publisher", "Shown under the pack name in WhatsApp, for new packs.")
        publisher = EditText(this).apply {
            setText(settings.publisher)
            setSingleLine()
        }
        col.addView(publisher, matchWrap())

        col.addView(label(
            "Changes apply to GIFs you add from now on.",
            13f, secondary = true,
        ).apply { setPadding(0, dp(24), 0, 0) }, matchWrap())

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onPause() {
        super.onPause()
        settings.publisher = publisher.text.toString()
        Emoji.split(emoji.text.toString()).takeIf { it.isNotEmpty() }?.let { settings.defaultEmoji = it.joinToString("") }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun LinearLayout.section(title: String, note: String) {
        addView(label(title, 16f, bold = true).apply { setPadding(0, dp(18), 0, dp(2)) }, matchWrap())
        addView(label(note, 13f, secondary = true).apply { setPadding(0, 0, 0, dp(6)) }, matchWrap())
    }

    private fun <T> LinearLayout.choice(options: List<Pair<String, T>>, current: T, onPick: (T) -> Unit) {
        val spinner = Spinner(context)
        spinner.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options.map { it.first })
        val idx = options.indexOfFirst { it.second == current }
        if (idx >= 0) spinner.setSelection(idx)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                onPick(options[position].second)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        addView(spinner, matchWrap())
    }
}
