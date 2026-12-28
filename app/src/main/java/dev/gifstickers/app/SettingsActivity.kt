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
    private lateinit var emoji: EditText
    private lateinit var publisher: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = StickerSettings(this)
        title = "Settings"
        actionBar?.setDisplayHomeAsUpEnabled(true)

        val col = vertical(dp(20))

        col.addView(label("Stickers", 20f, bold = true), matchWrap())
        col.section(
            "Size, file size and frame rate",
            "Set in the preview, with sliders; the last values are used for the next GIF. " +
                "Now: ${settings.stickerSize} px, up to ${settings.stickerMaxKb} KB, up to ${settings.stickerFps} fps. " +
                "WhatsApp's rules for packs are 512 px and 500 KB. When a GIF doesn't fit, the frame rate goes " +
                "down to 15 fps before the picture gets blocky patches. GIFs no faster than the frame rate keep their own timing.",
        )

        col.addView(Switch(this).apply {
            text = "Frame rate first: keep the frame rate even if grainy GIFs get blocky patches"
            isChecked = settings.framesFirst
            setPadding(0, dp(8), 0, dp(4))
            setOnCheckedChangeListener { _, on -> settings.framesFirst = on }
        }, matchWrap())

        col.addView(Switch(this).apply {
            text = "Freeze background shimmer (dither, camera grain) so motion gets the bytes"
            isChecked = settings.freezeNoise
            setPadding(0, dp(12), 0, dp(4))
            setOnCheckedChangeListener { _, on -> settings.freezeNoise = on }
        }, matchWrap())

        col.section("GIFs longer than 10 seconds", "WhatsApp stickers can't be longer than 10 seconds.")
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

        col.addView(label("Save as GIF", 20f, bold = true).apply { setPadding(0, dp(32), 0, 0) }, matchWrap())
        col.addView(label("For “Save as GIF instead” in the preview menu.", 13f, secondary = true), matchWrap())

        col.section("Size", "Width and height of the square GIF. Smaller means a much smaller file.")
        col.choice(
            listOf("512 × 512 (sticker size)" to 512, "384 × 384" to 384, "320 × 320" to 320, "256 × 256" to 256),
            settings.size,
        ) { settings.size = it }

        col.section("Frame limit", "Frames get evenly dropped above this. Timing stays the same.")
        col.choice(
            listOf("70 frames" to 70, "30 frames" to 30, "50 frames" to 50, "100 frames" to 100, "No limit" to 0),
            settings.maxFrames,
        ) { settings.maxFrames = it }

        col.section("Frame rate cap", "Frames above this rate are dropped. GIFs that are already slower stay untouched.")
        col.choice(
            listOf("10 fps" to 10, "15 fps" to 15, "20 fps" to 20, "25 fps" to 25, "30 fps" to 30, "50 fps" to 50),
            settings.maxFps,
        ) { settings.maxFps = it }

        col.section("File size limit", "With a limit, colours go down first (to 64 at most), then frames, until it fits.")
        col.choice(
            listOf("No limit" to 0, "5 MB" to 5 * 1024, "2 MB" to 2 * 1024, "1 MB" to 1024, "500 KB" to 500),
            settings.maxKb,
        ) { settings.maxKb = it }

        col.section("Colours", "GIFs can have up to 256. Fewer colours, smaller file.")
        col.choice(
            listOf("256 colours" to 256, "128 colours" to 128, "64 colours" to 64, "32 colours" to 32),
            settings.colors,
        ) { settings.colors = it }

        col.addView(Switch(this).apply {
            text = "Dithering (smoother gradients, bigger file)"
            isChecked = settings.dither
            setPadding(0, dp(18), 0, dp(4))
            setOnCheckedChangeListener { _, on -> settings.dither = on }
        }, matchWrap())

        col.addView(label(
            "Squaring (fit, fill, stretch, background, rounded corners) is chosen per GIF in the editor.",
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
