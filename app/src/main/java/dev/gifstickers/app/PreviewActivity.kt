package dev.gifstickers.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import dev.gifstickers.app.core.CancelledException
import dev.gifstickers.app.core.Framing
import dev.gifstickers.app.core.GifDecoder
import dev.gifstickers.app.core.GifPipeline
import dev.gifstickers.app.core.PipelineResult
import dev.gifstickers.app.core.StickerPipeline
import dev.gifstickers.app.core.StickerTooBigException
import java.io.File
import java.util.concurrent.Executors

/**
 * Step 2: make the sticker and play it. What plays here is the exact file WhatsApp gets
 * (shown at the same size WhatsApp shows it, so a small sticker looks as soft as it will).
 * Size, file size and frame rate can be changed here and the sticker made again.
 */
class PreviewActivity : Activity() {

    internal lateinit var addButton: Button
    internal lateinit var sendButton: Button
    internal lateinit var discardButton: Button
    internal lateinit var editButton: Button
    internal lateinit var remakeButton: Button
    internal lateinit var sizeBar: SeekBar
    internal lateinit var kbBar: SeekBar
    internal lateinit var fpsBar: SeekBar
    @Volatile internal var stickerReady = false
    @Volatile internal var addedTo: String? = null
    @Volatile internal var sticker: PipelineResult? = null

    private lateinit var view: CropView
    private lateinit var info: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var item: Session.Item
    private lateinit var framing: Framing
    private lateinit var settings: StickerSettings
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var cancelled = false
    @Volatile private var generation = 0

    // what the sliders say, and what the current sticker was made with
    private var size = StickerSettings.OFFICIAL_SIZE
    private var maxKb = StickerSettings.OFFICIAL_KB
    private var fps = 25
    private var madeWith: Triple<Int, Int, Int>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PackStore.init(this)
        val current = Session.current
        val f = current?.framing
        if (current == null || f == null) {
            finish()
            return
        }
        item = current
        framing = f
        settings = StickerSettings(this)
        size = settings.stickerSize
        maxKb = settings.stickerMaxKb
        fps = settings.stickerFps.coerceIn(MIN_FPS, MAX_FPS)
        title = "Preview"

        val root = vertical()
        progressRow = horizontal().apply {
            setPadding(dp(16), dp(10), dp(16), dp(4))
            addView(ProgressBar(context).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(22), dp(22)))
            progressText = label("Making the sticker…", 14f).apply { setPadding(dp(12), 0, 0, 0) }
            addView(progressText, weighted())
        }
        root.addView(progressRow, matchWrap())

        view = CropView(this, interactive = false).apply { setOnClickListener { togglePause() } }
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        info = label("", 13f, secondary = true).apply { setPadding(dp(16), dp(4), dp(16), dp(2)) }
        root.addView(info, matchWrap())

        // --- size, file size, frame rate ---
        val controls = vertical().apply { setPadding(dp(16), dp(2), dp(16), 0) }
        val sizeLabel = label("", 14f)
        val kbLabel = label("", 14f)
        val fpsLabel = label("", 14f)
        remakeButton = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Make again"
            isEnabled = false
            setOnClickListener { remake() }
        }
        fun refresh() {
            sizeLabel.text = "Size: $size px" + if (size == StickerSettings.OFFICIAL_SIZE) " (WhatsApp's rule)" else ""
            kbLabel.text = "File size: up to $maxKb KB" + if (maxKb == StickerSettings.OFFICIAL_KB) " (WhatsApp's rule)" else ""
            fpsLabel.text = "Frame rate: up to $fps fps"
            remakeButton.isEnabled = !making && madeWith != Triple(size, maxKb, fps)
        }
        refreshControls = ::refresh
        sizeBar = slider((size - StickerSettings.MIN_SIZE) / 2, (StickerSettings.OFFICIAL_SIZE - StickerSettings.MIN_SIZE) / 2) {
            size = StickerSettings.MIN_SIZE + 2 * it
            refresh()
        }
        kbBar = slider((maxKb - StickerSettings.MIN_KB) / 4, (StickerSettings.MAX_KB - StickerSettings.MIN_KB) / 4) {
            maxKb = StickerSettings.MIN_KB + 4 * it
            refresh()
        }
        fpsBar = slider(fps - MIN_FPS, MAX_FPS - MIN_FPS) {
            fps = MIN_FPS + it
            refresh()
        }
        controls.addView(sizeLabel, matchWrap())
        controls.addView(sizeBar, matchWrap())
        controls.addView(kbLabel, matchWrap())
        controls.addView(kbBar, matchWrap())
        controls.addView(fpsLabel, matchWrap())
        controls.addView(fpsBar, matchWrap())
        val controlButtons = horizontal()
        controlButtons.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "WhatsApp's rules"
            setOnClickListener {
                sizeBar.progress = (StickerSettings.OFFICIAL_SIZE - StickerSettings.MIN_SIZE) / 2
                kbBar.progress = (StickerSettings.OFFICIAL_KB - StickerSettings.MIN_KB) / 4
            }
        }, weighted())
        controlButtons.addView(remakeButton, weighted())
        controls.addView(controlButtons, matchWrap())
        root.addView(controls, matchWrap())

        // --- what to do with it ---
        val bar1 = horizontal().apply { setPadding(dp(12), 0, dp(12), 0) }
        editButton = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Edit"
            setOnClickListener { finish() } // RESULT_CANCELED: back to the editor, same GIF
        }
        discardButton = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Discard"
            isEnabled = false
            setOnClickListener {
                setResult(RESULT_OK)
                finish()
            }
        }
        bar1.addView(editButton, weighted())
        bar1.addView(discardButton, weighted())
        root.addView(bar1, matchWrap())

        val bar2 = horizontal().apply { setPadding(dp(12), 0, dp(12), dp(10)) }
        addButton = Button(this).apply {
            text = "Add to pack"
            isEnabled = false
            setOnClickListener { choosePack() }
        }
        sendButton = Button(this).apply {
            text = "Send to WhatsApp"
            isEnabled = false
            setOnClickListener { send() }
        }
        bar2.addView(addButton, weighted())
        bar2.addView(sendButton, weighted())
        root.addView(bar2, matchWrap())
        setContentView(root)

        refresh()
        makeSticker()
    }

    private var refreshControls: () -> Unit = {}
    private var making = false

    private fun slider(progress: Int, max: Int, onChange: (Int) -> Unit) = SeekBar(this).apply {
        this.max = max
        this.progress = progress
        setPadding(dp(4), dp(2), dp(4), dp(6))
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) = onChange(p)
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelled = true
        if (::view.isInitialized) view.drawable = null
        worker.shutdownNow()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Save sticker file")
        menu.add(0, 2, 0, "Save as GIF instead")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> saveSticker()
            2 -> saveGif()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun remake() {
        settings.stickerSize = size
        settings.stickerMaxKb = maxKb
        settings.stickerFps = fps
        makeSticker()
    }

    private fun makeSticker() {
        val gen = ++generation
        val opts = settings.pipelineOptions().copy(size = size, maxBytes = maxKb * 1024, fps = fps)
        madeWith = Triple(size, maxKb, fps)
        making = true
        stickerReady = false
        sticker = null
        addButton.isEnabled = false
        sendButton.isEnabled = false
        remakeButton.isEnabled = false
        progressRow.visibleIf(true)
        progressText.text = "Making the sticker…"
        worker.execute {
            try {
                val r = StickerPipeline(
                    GifDecoder(item.file.readBytes()), AndroidRenderer(framing, opts.size), opts,
                    onProgress = { msg -> runOnUiThread { if (gen == generation) progressText.text = "Making the sticker: $msg" } },
                    isCancelled = { cancelled || gen != generation },
                ).run()
                val f = File(cacheDir, "preview.webp").apply { writeBytes(r.webp) }
                val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(f))
                runOnUiThread {
                    if (isDestroyed || gen != generation) return@runOnUiThread
                    sticker = r
                    making = false
                    view.drawable = d
                    progressRow.visibleIf(false)
                    val official = r.size == StickerSettings.OFFICIAL_SIZE && r.webp.size <= StickerSettings.OFFICIAL_KB * 1024
                    info.text = "${r.size} px · ${r.fps} fps · ${r.frames} frames · ${formatSeconds(r.durationMs)} · " +
                        "${formatSize(r.webp.size)} · quality ${r.quality}" + (if (r.freeze > 0) " · freezing ${r.freeze}" else "") +
                        if (official) "" else "\nOutside WhatsApp's pack rules: Send to WhatsApp hands it over directly; a pack with it may be rejected."
                    addButton.isEnabled = true
                    sendButton.isEnabled = true
                    discardButton.isEnabled = true
                    stickerReady = true
                    refreshControls()
                }
            } catch (_: CancelledException) {
            } catch (e: StickerTooBigException) {
                failed(gen, e.message ?: "Too big for a sticker")
            } catch (e: OutOfMemoryError) {
                failed(gen, "Not enough memory for this GIF.")
            } catch (e: Exception) {
                failed(gen, "Couldn't make the sticker: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun failed(gen: Int, message: String) = runOnUiThread {
        if (isDestroyed || gen != generation) return@runOnUiThread
        progressRow.visibleIf(false)
        making = false
        info.text = message
        discardButton.isEnabled = true
        madeWith = null
        refreshControls()
    }

    private fun togglePause() {
        val d = view.drawable as? AnimatedImageDrawable ?: return
        if (d.isRunning) d.stop() else d.start()
    }

    /** Straight to WhatsApp as a file, outside any pack: no pack validation on the way. */
    private fun send() {
        val r = sticker ?: return
        val uri = ShareProvider.shareLoose(this, r.webp, item.name.substringBeforeLast('.') + "_${r.size}px")
        try {
            startActivity(WhatsApp.shareIntent(this, uri))
        } catch (_: ActivityNotFoundException) {
            toast("No app found to send it to")
        }
    }

    /** The pack the editor was opened for, else ask (last-used pack first). */
    private fun choosePack() {
        val target = Session.targetPack?.let { PackStore.get(it) }
        if (target != null && target.stickers.size < PackStore.MAX_STICKERS) {
            addTo(target.id)
            return
        }
        val packs = PackStore.all().filter { it.stickers.size < PackStore.MAX_STICKERS }
            .sortedByDescending { it.id == settings.lastPack }
        val names = packs.map { "${it.name}  (${it.stickers.size})" }.toMutableList()
        val canCreate = PackStore.all().size < PackStore.MAX_PACKS
        if (canCreate) names.add("+ New pack")
        if (names.isEmpty()) {
            toast("All packs are full")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Add to which pack?")
            .setItems(names.toTypedArray()) { _, which ->
                if (which < packs.size) {
                    addTo(packs[which].id)
                } else {
                    prompt("New pack", "My stickers", "Pack name") { name ->
                        addTo(PackStore.create(name, settings.publisher).id)
                    }
                }
            }
            .show()
    }

    internal fun addTo(packId: String) {
        val r = sticker ?: return
        addButton.isEnabled = false
        worker.execute {
            try {
                PackStore.addSticker(packId, r, settings.defaultEmoji, item.name)
                settings.lastPack = packId
                Session.targetPack = packId // the rest of this batch goes there too
                runOnUiThread {
                    addedTo = packId
                    toast("Added to “${PackStore.get(packId)?.name}”")
                    setResult(RESULT_OK)
                    finish()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    addButton.isEnabled = true
                    toast("Couldn't add it: ${e.message}")
                }
            }
        }
    }

    private fun saveSticker() {
        val r = sticker ?: return toast("The sticker isn't ready yet")
        worker.execute {
            try {
                GifExport.saveWebp(this, r.webp, item.name, r.size)
                runOnUiThread { toast("Sticker saved to ${GifExport.FOLDER} (${formatSize(r.webp.size)})") }
            } catch (e: Exception) {
                runOnUiThread { toast("Couldn't save it: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    private fun saveGif() {
        progressRow.visibleIf(true)
        progressText.text = "Making the GIF…"
        worker.execute {
            try {
                val g = GifPipeline(
                    GifDecoder(item.file.readBytes()), AndroidRenderer(framing, settings.size), settings.gifOptions(),
                    isCancelled = { cancelled },
                ).run()
                GifExport.save(this, g.gif, item.name)
                runOnUiThread {
                    progressRow.visibleIf(false)
                    toast("GIF saved to ${GifExport.FOLDER} (${formatSize(g.gif.size)}, ${g.frames} frames)")
                }
            } catch (_: CancelledException) {
            } catch (e: Exception) {
                runOnUiThread {
                    progressRow.visibleIf(false)
                    toast("Couldn't save the GIF: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    companion object {
        const val MIN_FPS = 10
        const val MAX_FPS = 30
    }
}
