package dev.gifstickers.app

import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.GridView
import android.widget.ListView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.gifstickers.app.core.Framing
import dev.gifstickers.app.core.GifDecoder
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

/** Runs on a real Android (emulator in CI): real Canvas, real WebP encoder and decoder, real screens. */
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

    private fun <T> onMain(block: () -> T): T {
        var r: Any? = null
        instr.runOnMainSync { r = block() }
        @Suppress("UNCHECKED_CAST")
        return r as T
    }

    private fun <T : View> find(v: View, cls: Class<T>): T? {
        if (cls.isInstance(v)) return cls.cast(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i), cls)?.let { return it }
        return null
    }

    /** What WhatsApp's validator checks on an animated sticker file (StickerPackValidator.java). */
    private fun checkStickerFile(name: String, bytes: ByteArray) {
        assertTrue("$name: ${bytes.size} bytes > 500 KB", bytes.size <= 500 * 1024)
        fun u32(o: Int) = (bytes[o].toInt() and 255) or ((bytes[o + 1].toInt() and 255) shl 8) or
            ((bytes[o + 2].toInt() and 255) shl 16) or ((bytes[o + 3].toInt() and 255) shl 24)
        fun u24(o: Int) = (bytes[o].toInt() and 255) or ((bytes[o + 1].toInt() and 255) shl 8) or ((bytes[o + 2].toInt() and 255) shl 16)
        fun id(o: Int) = String(bytes, o, 4, Charsets.US_ASCII)
        assertEquals("$name RIFF", "RIFF", id(0))
        assertEquals("$name WEBP", "WEBP", id(8))
        assertEquals("$name RIFF size", (bytes.size - 8).toLong(), u32(4).toLong())
        var pos = 12
        var frames = 0
        var total = 0
        var w = 0
        var h = 0
        while (pos + 8 <= bytes.size) {
            val size = u32(pos + 4)
            when (id(pos)) {
                "VP8X" -> {
                    assertTrue("$name: animation flag", (bytes[pos + 8].toInt() and 0x02) != 0)
                    w = u24(pos + 12) + 1
                    h = u24(pos + 15) + 1
                }
                "ANMF" -> {
                    val d = u24(pos + 8 + 12)
                    assertTrue("$name: frame $frames lasts $d ms (< 8)", d >= 8)
                    total += d
                    frames++
                }
            }
            pos += 8 + size + (size and 1)
        }
        assertEquals("$name: chunks end exactly at the file end", bytes.size.toLong(), pos.toLong())
        assertEquals("$name width", 512L, w.toLong())
        assertEquals("$name height", 512L, h.toLong())
        assertTrue("$name: $frames frames (needs > 1)", frames > 1)
        assertTrue("$name: $total ms total (> 10 s)", total <= 10_000)
        val out = File(app.cacheDir, "check_$name.webp").apply { writeBytes(bytes) }
        val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(out))
        assertTrue("$name decoded as ${d.javaClass.simpleName}", d is AnimatedImageDrawable)
        assertEquals("$name decoded width", 512L, d.intrinsicWidth.toLong())
    }

    @Test
    fun stickerEncoderOnDevice() {
        val cases: List<Pair<String, (Int, Int) -> Framing>> = listOf(
            "transparent.gif" to { w, h -> Framing.fit(w, h) },
            "opaque.gif" to { w, h -> Framing.fill(w, h, 0xFFFFFFFF.toInt(), true) },
            "long.gif" to { _, _ -> Framing.stretch(0xFF000000.toInt()) },
            "dispose_prev.gif" to { w, h -> Framing.fill(w, h).scaled(1.7f, 0.5f, 0.5f).moved(0.2f, -0.1f) },
            "static.gif" to { w, h -> Framing.fit(w, h, 0, true) },
        )
        for ((name, framing) in cases) {
            val src = GifDecoder(gif(name).readBytes())
            val r = StickerPipeline(src, AndroidRenderer(framing(src.width, src.height), 512), PipelineOptions()).run()
            checkStickerFile(name, r.webp)
        }
        // full-frame noise at half the budget: has to give up frame rate (the JVM encoder lands at 15 fps too)
        val src = GifDecoder(gif("opaque.gif").readBytes())
        val tight = StickerPipeline(src, AndroidRenderer(Framing.fit(src.width, src.height), 512), PipelineOptions(maxBytes = 250 * 1024)).run()
        assertTrue("tight budget size ${tight.webp.size}", tight.webp.size <= 250 * 1024)
        assertTrue("tight budget fps ${tight.fps}", tight.fps in 6..25)
        checkStickerFile("opaque.gif at 250 KB", tight.webp)
    }

    @Test
    fun makePackAndReadItLikeWhatsApp() {
        PackStore.init(app)
        val pack = onMain { PackStore.create("Test pack", "Tester") }
        val names = arrayOf("transparent.gif", "long.gif", "dispose_prev.gif")
        val latch = CountDownLatch(1)
        val uris = names.map { Uri.fromFile(gif(it)) }
        instr.runOnMainSync { Session.import(app, uris, pack.id) { _, _ -> latch.countDown() } }
        assertTrue("import", latch.await(30, TimeUnit.SECONDS))

        // Not closed with use {}: the editor closes itself after the last GIF, and closing the
        // scenario of an activity that is already gone throws inside androidx.test.
        ActivityScenario.launch(EditorActivity::class.java).let { scenario ->
            var editor: EditorActivity? = null
            scenario.onActivity { editor = it }
            val e = editor!!
            var monitor: Instrumentation.ActivityMonitor? = null
            for (k in 1..names.size) {
                waitFor(30_000, "GIF $k in the editor") { onMain { Session.progress.first == k && e.loaded && e.createButton.isEnabled } }
                // a fresh monitor each time: an old one also fires when an activity resumes
                monitor?.let { instr.removeMonitor(it) }
                monitor = instr.addMonitor(PreviewActivity::class.java.name, null, false)
                instr.runOnMainSync { e.createButton.performClick() }
                val p = monitor.waitForActivityWithTimeout(30_000) as PreviewActivity?
                assertNotNull("preview $k didn't open", p)
                waitFor(180_000, "sticker $k") { p!!.stickerReady }
                instr.runOnMainSync { p!!.addButton.performClick() } // target pack is set: adds directly
                waitFor(30_000, "sticker $k in the pack") { (PackStore.get(pack.id)?.stickers?.size ?: 0) >= k }
            }
            monitor?.let { instr.removeMonitor(it) }
            waitFor(15_000, "editor to close") { onMain { e.isFinishing || e.isDestroyed } }
        }

        // --- read the pack back through the provider, the way WhatsApp does ---
        val authority = StickerContentProvider.authority(app)
        val resolver = app.contentResolver
        fun uri(vararg path: String) = Uri.Builder().scheme("content").authority(authority).apply { path.forEach { appendPath(it) } }.build()

        resolver.query(uri("metadata", pack.id), null, null, null, null)!!.use { c ->
            assertTrue("pack row", c.moveToFirst())
            val idCol = c.getString(c.getColumnIndexOrThrow("sticker_pack_identifier"))
            assertTrue("identifier '$idCol' has only allowed characters", idCol.matches(Regex("[\\w-.,'\\s]+")) && !idCol.contains(".."))
            assertTrue("name length", c.getString(c.getColumnIndexOrThrow("sticker_pack_name")).length in 1..128)
            assertTrue("publisher length", c.getString(c.getColumnIndexOrThrow("sticker_pack_publisher")).length in 1..128)
            assertEquals("animated pack", 1L, c.getInt(c.getColumnIndexOrThrow("animated_sticker_pack")).toLong())
            val tray = c.getString(c.getColumnIndexOrThrow("sticker_pack_icon"))
            resolver.openAssetFileDescriptor(uri("stickers_asset", pack.id, tray), "r")!!.use { fd ->
                val bytes = fd.createInputStream().readBytes()
                assertTrue("tray ${bytes.size} bytes (max 50 KB)", bytes.size <= 50 * 1024)
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                assertTrue("tray ${o.outWidth}x${o.outHeight}", o.outWidth in 24..512 && o.outWidth == o.outHeight)
            }
        }
        var count = 0
        resolver.query(uri("stickers", pack.id), null, null, null, null)!!.use { c ->
            while (c.moveToNext()) {
                count++
                val file = c.getString(c.getColumnIndexOrThrow("sticker_file_name"))
                val emojis = c.getString(c.getColumnIndexOrThrow("sticker_emoji")).split(",").filter { it.isNotEmpty() }
                assertTrue("$file emojis $emojis", emojis.size in 1..3)
                resolver.openAssetFileDescriptor(uri("stickers_asset", pack.id, file), "r")!!.use { fd ->
                    checkStickerFile(file, fd.createInputStream().readBytes())
                }
            }
        }
        assertEquals("stickers listed", names.size.toLong(), count.toLong())

        // --- the pack screen (where v1 crashed), rotated, and Add to WhatsApp without WhatsApp ---
        val intent = Intent(app, PackActivity::class.java).putExtra(PackActivity.EXTRA_PACK, pack.id)
        ActivityScenario.launch<PackActivity>(intent).use { s ->
            Thread.sleep(2000)
            s.onActivity { a -> assertTrue("pack grid empty", find(a.window.decorView, GridView::class.java)!!.childCount > 0) }
            s.recreate()
            Thread.sleep(1500)
            s.onActivity { a ->
                assertTrue("pack grid empty after recreate", find(a.window.decorView, GridView::class.java)!!.childCount > 0)
                a.whatsAppButton.performClick() // no WhatsApp on the emulator: must just say so
            }
            Thread.sleep(500)
        }
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            Thread.sleep(1500)
            s.onActivity { a -> assertTrue("pack list empty", find(a.window.decorView, ListView::class.java)!!.childCount > 0) }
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
