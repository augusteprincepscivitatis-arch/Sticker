package dev.gifstickers.app

import android.app.Activity
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import dev.gifstickers.app.core.CancelledException
import dev.gifstickers.app.core.Framing
import dev.gifstickers.app.core.GifDecoder
import dev.gifstickers.app.core.GifPipeline
import dev.gifstickers.app.core.GifResult
import dev.gifstickers.app.core.PipelineOptions
import dev.gifstickers.app.core.PipelineResult
import dev.gifstickers.app.core.StickerPipeline
import java.io.File
import java.util.concurrent.Executors

/** Step 2: make the GIF, play it, and only save it if it looks right. */
class PreviewActivity : Activity() {

    internal lateinit var saveButton: Button
    internal lateinit var discardButton: Button
    internal lateinit var editButton: Button
    internal lateinit var gifTab: Button
    internal lateinit var webpTab: Button
    @Volatile internal var gifReady = false
    @Volatile internal var webpReady = false

    private lateinit var view: CropView
    private lateinit var info: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var item: Session.Item
    private lateinit var framing: Framing
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var cancelled = false

    private var gif: GifResult? = null
    private var gifDrawable: Drawable? = null
    private var webp: PipelineResult? = null
    private var webpDrawable: Drawable? = null
    private var showingWebp = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val it = Session.current
        val f = it?.framing
        if (it == null || f == null) {
            finish()
            return
        }
        item = it
        framing = f
        title = "Preview"

        val root = vertical()
        progressRow = horizontal().apply {
            setPadding(dp(16), dp(10), dp(16), dp(4))
            addView(ProgressBar(context).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(22), dp(22)))
            progressText = label("Making the GIF…", 14f).apply { setPadding(dp(12), 0, 0, 0) }
            addView(progressText, weighted())
        }
        root.addView(progressRow, matchWrap())

        view = CropView(this, interactive = false).apply {
            setOnClickListener { togglePause() }
        }
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val tabs = horizontal().apply { setPadding(dp(12), 0, dp(12), 0) }
        gifTab = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "GIF"
            isEnabled = false
            setOnClickListener { showGif() }
        }
        webpTab = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "As WebP sticker"
            isEnabled = false
            setOnClickListener { showWebp() }
        }
        tabs.addView(gifTab, weighted())
        tabs.addView(webpTab, weighted())
        root.addView(tabs, matchWrap())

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
        saveButton = Button(this).apply {
            text = "Save"
            isEnabled = false
            setOnClickListener { save() }
        }
        bar.addView(editButton, weighted())
        bar.addView(discardButton, weighted())
        bar.addView(saveButton, weighted(1.3f))
        root.addView(bar, matchWrap())
        setContentView(root)

        makeGif()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelled = true
        if (::view.isInitialized) view.drawable = null
        worker.shutdownNow()
    }

    private fun makeGif() {
        val settings = StickerSettings(this)
        worker.execute {
            try {
                val dec = GifDecoder(item.file.readBytes())
                val r = GifPipeline(
                    dec, AndroidRenderer(framing, settings.size), settings.gifOptions(),
                    onProgress = { msg -> runOnUiThread { progressText.text = msg } },
                    isCancelled = { cancelled },
                ).run()
                val f = File(cacheDir, "preview.gif").apply { writeBytes(r.gif) }
                val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(f))
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    gif = r
                    gifDrawable = d
                    progressRow.visibleIf(false)
                    saveButton.isEnabled = true
                    discardButton.isEnabled = true
                    gifTab.isEnabled = true
                    webpTab.isEnabled = true
                    showGif()
                    gifReady = true
                }
            } catch (_: CancelledException) {
            } catch (e: OutOfMemoryError) {
                failed("Not enough memory for this GIF. Try a smaller output size in Settings.")
            } catch (e: Exception) {
                failed("Couldn't make the GIF: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun failed(message: String) = runOnUiThread {
        if (isDestroyed) return@runOnUiThread
        progressRow.visibleIf(false)
        info.text = message
    }

    private fun showGif() {
        val r = gif ?: return
        showingWebp = false
        highlight(mapOf(0 to gifTab, 1 to webpTab), 0)
        view.drawable = gifDrawable
        info.text = "GIF · ${r.size}×${r.size} · ${r.frames} frames · ${formatSeconds(r.durationMs)} · " +
            "${formatSize(r.gif.size)} · ${r.colors} colours\nTap the picture to pause."
    }

    /** What a sticker maker will roughly turn this GIF into: WhatsApp's 512×512 animated WebP. */
    private fun showWebp() {
        val r = gif ?: return
        showingWebp = true
        highlight(mapOf(0 to gifTab, 1 to webpTab), 1)
        val ready = webpDrawable
        if (ready != null) {
            view.drawable = ready
            webpInfo()
            return
        }
        progressRow.visibleIf(true)
        progressText.text = "Making the WebP version…"
        worker.execute {
            try {
                val w = StickerPipeline(
                    GifDecoder(r.gif), AndroidRenderer(Framing.stretch(), 512), PipelineOptions(),
                    isCancelled = { cancelled },
                ).run()
                val f = File(cacheDir, "preview.webp").apply { writeBytes(w.webp) }
                val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(f))
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    webp = w
                    webpDrawable = d
                    progressRow.visibleIf(false)
                    if (showingWebp) {
                        view.drawable = d
                        webpInfo()
                    }
                    webpReady = true
                }
            } catch (_: CancelledException) {
            } catch (e: Exception) {
                failed("Couldn't make the WebP preview: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun webpInfo() {
        val w = webp ?: return
        info.text = "As a WhatsApp sticker: animated WebP · 512×512 · ${w.frames} frames · " +
            "${formatSize(w.webp.size)}\nRoughly what a sticker maker makes of the GIF. Only the GIF gets saved."
    }

    private fun togglePause() {
        val d = view.drawable as? AnimatedImageDrawable ?: return
        if (d.isRunning) d.stop() else d.start()
    }

    private fun save() {
        val r = gif ?: return
        saveButton.isEnabled = false
        worker.execute {
            val saved = ResultStore.add(r, item.name)
            runOnUiThread {
                toast(if (saved.savedUri != null) "Saved to ${ResultStore.FOLDER}" else "Saved in the app (couldn't write to ${ResultStore.FOLDER})")
                setResult(RESULT_OK)
                finish()
            }
        }
    }
}
