package dev.gifstickers.app

import android.app.Instrumentation
import android.content.Intent
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.GridView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.gifstickers.app.core.Framing
import dev.gifstickers.app.core.GifDecoder
import dev.gifstickers.app.core.GifOptions
import dev.gifstickers.app.core.GifPipeline
import dev.gifstickers.app.core.PipelineOptions
import dev.gifstickers.app.core.StickerPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs on a real Android (emulator in CI): real Canvas, real decoders, real screens. */
@RunWith(AndroidJUnit4::class)
class SmokeTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val app = instr.targetContext

    private fun gif(name: String): File {
        val f = File(app.cacheDir, "test_$name")
        instr.context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    private fun waitFor(ms: Long, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > end) fail("timed out waiting for $what")
            Thread.sleep(200)
        }
    }

    /** Reads app state on the main thread, so several values are read consistently. */
    private fun <T> onMain(block: () -> T): T {
        var r: Any? = null
        instr.runOnMainSync { r = block() }
        @Suppress("UNCHECKED_CAST")
        return r as T
    }

    private fun findGrid(v: View): GridView? {
        if (v is GridView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findGrid(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun findText(v: View, text: String): View? {
        if (v is android.widget.TextView && v.text?.toString() == text) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findText(v.getChildAt(i), text)?.let { return it }
        return null
    }

    private fun import(vararg names: String) {
        val latch = CountDownLatch(1)
        var count = 0
        val uris = names.map { Uri.fromFile(gif(it)) }
        instr.runOnMainSync {
            Session.import(app, uris) { n, _ ->
                count = n
                latch.countDown()
            }
        }
        assertTrue("import timed out", latch.await(30, TimeUnit.SECONDS))
        assertEquals("imported", names.size.toLong(), count.toLong())
    }

    @Test
    fun gifEncoderOnDevice() {
        val cases: List<Pair<String, (Int, Int) -> Framing>> = listOf(
            "transparent.gif" to { w, h -> Framing.fit(w, h) },
            "opaque.gif" to { w, h -> Framing.fill(w, h, 0xFFFFFFFF.toInt(), true) },
            "long.gif" to { _, _ -> Framing.stretch(0xFF000000.toInt()) },
            "dispose_prev.gif" to { w, h -> Framing.fill(w, h).scaled(1.7f, 0.5f, 0.5f).moved(0.2f, -0.1f) },
            "static.gif" to { w, h -> Framing.fit(w, h, 0, true) },
        )
        for ((name, framing) in cases) {
            val src = GifDecoder(gif(name).readBytes())
            val r = GifPipeline(src, AndroidRenderer(framing(src.width, src.height), 512), GifOptions()).run()
            val back = GifDecoder(r.gif)
            assertEquals("$name width", 512L, back.width.toLong())
            assertTrue("$name has ${r.frames} frames", r.frames in 1..70)
            assertTrue("$name lasts ${r.durationMs} ms", r.durationMs <= 10_000)
            val out = File(app.cacheDir, "$name.out.gif").apply { writeBytes(r.gif) }
            val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(out))
            assertEquals("$name decoded width", 512L, d.intrinsicWidth.toLong())
            if (r.frames > 1) assertTrue("$name decoded as ${d.javaClass.simpleName}", d is AnimatedImageDrawable)
        }
        // size limit
        val src = GifDecoder(gif("opaque.gif").readBytes())
        val limited = GifPipeline(src, AndroidRenderer(Framing.fit(src.width, src.height), 512), GifOptions(maxBytes = 400 * 1024)).run()
        assertTrue("size limit: ${limited.gif.size}", limited.gif.size <= 400 * 1024)
        // the "As WebP sticker" preview path
        val w = StickerPipeline(GifDecoder(limited.gif), AndroidRenderer(Framing.stretch(), 512), PipelineOptions()).run()
        assertTrue("webp size", w.webp.size <= 500 * 1024)
    }

    @Test
    fun editPreviewSaveFlow() {
        ResultStore.init(app)
        val before = ResultStore.all().size
        import("transparent.gif", "long.gif")

        val previews = instr.addMonitor(PreviewActivity::class.java.name, null, false)
        ActivityScenario.launch(EditorActivity::class.java).use { scenario ->
            var editor: EditorActivity? = null
            scenario.onActivity { editor = it }
            val e = editor!!
            waitFor(30_000, "editor to load") { onMain { e.loaded && e.createButton.isEnabled } }
            Thread.sleep(800) // let the animated GIF draw a few frames

            // pick "Fill", nudge it like a drag, create
            instr.runOnMainSync {
                findText(e.window.decorView, "Fill")!!.performClick()
                e.crop.framing = e.crop.framing.moved(0.05f, 0f)
                e.createButton.performClick()
            }
            val p = previews.waitForActivityWithTimeout(30_000) as PreviewActivity?
            assertNotNull("preview didn't open", p)
            waitFor(120_000, "GIF to be made") { p!!.gifReady }
            instr.runOnMainSync { p!!.webpTab.performClick() }
            waitFor(120_000, "WebP preview") { p!!.webpReady }
            instr.runOnMainSync { p!!.gifTab.performClick() }
            Thread.sleep(500)
            instr.runOnMainSync { p!!.saveButton.performClick() }
            waitFor(30_000, "save") { ResultStore.all().size >= before + 1 }

            // the editor moves on to the second GIF
            waitFor(30_000, "second GIF in editor; events=${e.events}") {
                onMain { Session.progress.first == 2 && e.loaded && e.createButton.isEnabled }
            }
            // a fresh monitor: the old one also fires when an activity resumes, so it can hand back the first preview
            instr.removeMonitor(previews)
            val previews2 = instr.addMonitor(PreviewActivity::class.java.name, null, false)
            instr.runOnMainSync { e.createButton.performClick() }
            val p2 = previews2.waitForActivityWithTimeout(30_000) as PreviewActivity?
            instr.removeMonitor(previews2)
            assertNotNull("second preview didn't open", p2)
            assertTrue("got the first preview again", p2 !== p)
            waitFor(120_000, "second GIF") { p2!!.gifReady }
            instr.runOnMainSync { p2!!.discardButton.performClick() }
            val end = System.currentTimeMillis() + 15_000
            while (!onMain { e.isFinishing || e.isDestroyed }) {
                if (System.currentTimeMillis() > end) {
                    fail("editor didn't close after the last GIF. events=${e.events} progress=${Session.progress} " +
                        "current=${Session.current?.name} p2.finishing=${p2!!.isFinishing} p2.destroyed=${p2.isDestroyed}")
                }
                Thread.sleep(200)
            }
        }
        assertEquals("saved count", (before + 1).toLong(), ResultStore.all().size.toLong())

        // home screen with results (the grid that crashed in v1), and a rotation-style recreate
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            Thread.sleep(2000)
            s.onActivity { a -> assertTrue("grid is empty", findGrid(a.window.decorView)!!.childCount > 0) }
            s.recreate()
            Thread.sleep(1500)
            s.onActivity { a -> assertTrue("grid empty after recreate", findGrid(a.window.decorView)!!.childCount > 0) }
        }
        ActivityScenario.launch(SettingsActivity::class.java).use { Thread.sleep(800) }
    }

    @Test
    fun sharedGifOpensEditor() {
        val editors: Instrumentation.ActivityMonitor = instr.addMonitor(EditorActivity::class.java.name, null, false)
        val share = Intent(Intent.ACTION_SEND)
            .setClass(app, ShareReceiverActivity::class.java)
            .setType("image/gif")
            .putExtra(Intent.EXTRA_STREAM, Uri.fromFile(gif("dispose_prev.gif")))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(share)
        val e = editors.waitForActivityWithTimeout(30_000) as EditorActivity?
        assertNotNull("editor didn't open from share", e)
        waitFor(30_000, "shared GIF to load") { e!!.loaded }
        instr.removeMonitor(editors)
        instr.runOnMainSync { e!!.finish() }
    }
}
