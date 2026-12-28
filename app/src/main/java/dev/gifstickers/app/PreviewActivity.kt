package dev.gifstickers.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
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
 * Step 2: make the sticker and play it. What plays here is the exact file WhatsApp gets:
 * stickers from a pack aren't converted again, so this is what it will look like in chats.
 */
class PreviewActivity : Activity() {

    internal lateinit var addButton: Button
    internal lateinit var discardButton: Button
    internal lateinit var editButton: Button
    @Volatile internal var stickerReady = false
    @Volatile internal var addedTo: String? = null

    private lateinit var view: CropView
    private lateinit var info: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var item: Session.Item
    private lateinit var framing: Framing
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var cancelled = false
    private var sticker: PipelineResult? = null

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

        info = label("", 14f, secondary = true).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
        root.addView(info, matchWrap())

        val bar = horizontal().apply { setPadding(dp(12), dp(6), dp(12), dp(10)) }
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
        addButton = Button(this).apply {
            text = "Add to pack"
            isEnabled = false
            setOnClickListener { choosePack() }
        }
        bar.addView(editButton, weighted())
        bar.addView(discardButton, weighted())
        bar.addView(addButton, weighted(1.4f))
        root.addView(bar, matchWrap())
        setContentView(root)

        makeSticker()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelled = true
        if (::view.isInitialized) view.drawable = null
        worker.shutdownNow()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Save as GIF instead")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == 1) {
            saveGif()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun makeSticker() {
        val settings = StickerSettings(this)
        worker.execute {
            try {
                val r = StickerPipeline(
                    GifDecoder(item.file.readBytes()), AndroidRenderer(framing, 512), settings.pipelineOptions(),
                    onProgress = { msg -> runOnUiThread { progressText.text = "Making the sticker: $msg" } },
                    isCancelled = { cancelled },
                ).run()
                val f = File(cacheDir, "preview.webp").apply { writeBytes(r.webp) }
                val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(f))
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    sticker = r
                    view.drawable = d
                    progressRow.visibleIf(false)
                    info.text = "Sticker · ${r.fps} fps · ${r.frames} frames · ${formatSeconds(r.durationMs)} · " +
                        "${formatSize(r.webp.size)} · quality ${r.quality}\nTap the picture to pause."
                    addButton.isEnabled = true
                    discardButton.isEnabled = true
                    stickerReady = true
                }
            } catch (_: CancelledException) {
            } catch (e: StickerTooBigException) {
                failed(e.message ?: "Too big for a sticker")
            } catch (e: OutOfMemoryError) {
                failed("Not enough memory for this GIF.")
            } catch (e: Exception) {
                failed("Couldn't make the sticker: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun failed(message: String) = runOnUiThread {
        if (isDestroyed) return@runOnUiThread
        progressRow.visibleIf(false)
        info.text = message
        discardButton.isEnabled = true
    }

    private fun togglePause() {
        val d = view.drawable as? AnimatedImageDrawable ?: return
        if (d.isRunning) d.stop() else d.start()
    }

    /** The pack the editor was opened for, else ask (last-used pack first). */
    private fun choosePack() {
        val settings = StickerSettings(this)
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
        val settings = StickerSettings(this)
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

    private fun saveGif() {
        val settings = StickerSettings(this)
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
}
