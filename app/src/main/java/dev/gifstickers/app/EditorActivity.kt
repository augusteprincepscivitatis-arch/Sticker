package dev.gifstickers.app

import android.app.Activity
import android.content.Intent
import android.graphics.ImageDecoder
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import dev.gifstickers.app.core.Framing
import dev.gifstickers.app.core.GifDecoder
import java.util.concurrent.Executors

/** Step 1 for each GIF: choose how it becomes square. */
class EditorActivity : Activity() {

    companion object {
        private const val REQ_PREVIEW = 30
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val BLACK = 0xFF000000.toInt()
    }

    internal lateinit var crop: CropView
    internal lateinit var createButton: Button
    @Volatile internal var loaded = false
    /** Lifecycle trail, for tests and bug reports. */
    internal val events: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

    private lateinit var settings: StickerSettings
    private lateinit var info: TextView
    private lateinit var rounded: Switch
    private val modeButtons = LinkedHashMap<SquareMode, Button>()
    private val bgButtons = LinkedHashMap<Int, Button>()
    private val loader = Executors.newSingleThreadExecutor()
    private var srcW = 1
    private var srcH = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PackStore.init(this)
        settings = StickerSettings(this)
        if (Session.current == null) {
            finish()
            return
        }
        actionBar?.setDisplayHomeAsUpEnabled(true)

        val root = vertical()
        info = label("", 13f, secondary = true).apply { setPadding(dp(16), dp(10), dp(16), 0) }
        root.addView(info, matchWrap())

        crop = CropView(this, interactive = true).apply {
            onUserChange = { highlight(modeButtons, null) }
        }
        root.addView(crop, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(label("Drag to move · pinch to zoom", 13f, secondary = true).apply {
            gravity = android.view.Gravity.CENTER
        }, matchWrap())

        val modes = horizontal().apply { setPadding(dp(12), dp(8), dp(12), 0) }
        for ((mode, text) in listOf(SquareMode.FIT to "Fit", SquareMode.FILL to "Fill", SquareMode.STRETCH to "Stretch")) {
            val b = Button(this).apply {
                this.text = text
                setOnClickListener { applyMode(mode) }
            }
            modeButtons[mode] = b
            modes.addView(b, weighted())
        }
        root.addView(modes, matchWrap())

        val bgs = horizontal().apply { setPadding(dp(12), 0, dp(12), 0) }
        bgs.addView(label("Background", 14f).apply { setPadding(dp(4), 0, dp(8), 0) })
        for ((color, text) in listOf(0 to "None", WHITE to "White", BLACK to "Black")) {
            val b = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                this.text = text
                setOnClickListener { applyBackground(color) }
            }
            bgButtons[color] = b
            bgs.addView(b, weighted())
        }
        root.addView(bgs, matchWrap())

        rounded = Switch(this).apply {
            text = "Rounded corners"
            setPadding(dp(16), 0, dp(16), 0)
            setOnCheckedChangeListener { _, on ->
                settings.lastRounded = on
                crop.framing = crop.framing.copy(rounded = on)
            }
        }
        root.addView(rounded, matchWrap())

        val bar = horizontal().apply { setPadding(dp(12), dp(6), dp(12), dp(10)) }
        bar.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Skip"
            setOnClickListener { next() }
        }, weighted(0.6f))
        createButton = Button(this).apply {
            text = "Make sticker"
            isEnabled = false
            setOnClickListener { create() }
        }
        bar.addView(createButton, weighted(1.4f))
        root.addView(bar, matchWrap())
        setContentView(root)

        load()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::crop.isInitialized) crop.drawable = null
        loader.shutdownNow()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Settings")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> finish()
            1 -> startActivity(Intent(this, SettingsActivity::class.java))
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun load() {
        events.add("load ${Session.progress}")
        loaded = false
        createButton.isEnabled = false
        val item = Session.current ?: run {
            finish()
            return
        }
        val (pos, total) = Session.progress
        title = if (total > 1) "Square it · $pos of $total" else "Square it"
        info.text = item.name
        loader.execute {
            try {
                val gif = GifDecoder(item.file.readBytes())
                val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(item.file))
                runOnUiThread {
                    if (isDestroyed || Session.current !== item) return@runOnUiThread
                    srcW = gif.width
                    srcH = gif.height
                    info.text = "${item.name} · ${gif.width}×${gif.height} · ${gif.frames.size} frames · " +
                        formatSeconds(gif.totalDurationMs.toInt())
                    crop.drawable = d
                    val saved = item.framing
                    if (saved != null) {
                        crop.framing = saved
                        highlight(modeButtons, null)
                    } else {
                        crop.framing = preset(settings.lastMode, settings.lastBackground, settings.lastRounded)
                        highlight(modeButtons, settings.lastMode)
                    }
                    highlight(bgButtons, crop.framing.background)
                    rounded.isChecked = crop.framing.rounded
                    createButton.isEnabled = true
                    loaded = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("${item.name}: couldn't open it (${e.message ?: e.javaClass.simpleName})")
                    next()
                }
            }
        }
    }

    private fun preset(mode: SquareMode, background: Int, round: Boolean): Framing = when (mode) {
        SquareMode.FIT -> Framing.fit(srcW, srcH, background, round)
        SquareMode.FILL -> Framing.fill(srcW, srcH, background, round)
        SquareMode.STRETCH -> Framing.stretch(background, round)
    }

    private fun applyMode(mode: SquareMode) {
        settings.lastMode = mode
        crop.framing = preset(mode, crop.framing.background, crop.framing.rounded)
        highlight(modeButtons, mode)
    }

    private fun applyBackground(color: Int) {
        settings.lastBackground = color
        crop.framing = crop.framing.copy(background = color)
        highlight(bgButtons, color)
    }

    private fun create() {
        val item = Session.current ?: return
        item.framing = crop.framing
        events.add("create ${item.name}")
        startActivityForResult(Intent(this, PreviewActivity::class.java), REQ_PREVIEW)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        events.add("result $requestCode $resultCode")
        // RESULT_OK = saved or discarded; anything else = back to editing this one
        if (requestCode == REQ_PREVIEW && resultCode == RESULT_OK) next()
    }

    private fun next() {
        Session.advance()
        events.add("next -> ${Session.current?.name ?: "done"}")
        if (Session.current != null) load() else finish()
    }
}
