package dev.gifstickers.app

import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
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
    private fun checkStickerFile(name: String, bytes: ByteArray, size: Int = 512, maxKb: Int = 500) {
        assertTrue("$name: ${bytes.size} bytes > $maxKb KB", bytes.size <= maxKb * 1024)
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
        assertEquals("$name width", size.toLong(), w.toLong())
        assertEquals("$name height", size.toLong(), h.toLong())
        assertTrue("$name: $frames frames (needs > 1)", frames > 1)
        assertTrue("$name: $total ms total (> 10 s)", total <= 10_000)
        val out = File(app.cacheDir, "check_$name.webp").apply { writeBytes(bytes) }
        val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(out))
        assertTrue("$name decoded as ${d.javaClass.simpleName}", d is AnimatedImageDrawable)
        assertEquals("$name decoded width", size.toLong(), d.intrinsicWidth.toLong())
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

    /** Rebuilds every frame of an animated WebP on the device (still frames via BitmapFactory, then compositing). */
    private fun eachFrame(bytes: ByteArray, size: Int, onFrame: (Int, IntArray) -> Unit) {
        fun u32(o: Int) = (bytes[o].toInt() and 255) or ((bytes[o + 1].toInt() and 255) shl 8) or
            ((bytes[o + 2].toInt() and 255) shl 16) or ((bytes[o + 3].toInt() and 255) shl 24)
        fun u24(o: Int) = (bytes[o].toInt() and 255) or ((bytes[o + 1].toInt() and 255) shl 8) or ((bytes[o + 2].toInt() and 255) shl 16)
        val canvas = IntArray(size * size)
        var pos = 12
        var index = 0
        while (pos + 8 <= bytes.size) {
            val chunkSize = u32(pos + 4)
            if (String(bytes, pos, 4, Charsets.US_ASCII) == "ANMF") {
                val p = pos + 8
                val x = u24(p) * 2
                val y = u24(p + 3) * 2
                val w = u24(p + 6) + 1
                val h = u24(p + 9) + 1
                val blend = (bytes[p + 15].toInt() and 0x02) == 0
                val body = bytes.copyOfRange(p + 16, p + chunkSize)
                val still = java.io.ByteArrayOutputStream().apply {
                    fun le(v: Int, n: Int) { for (i in 0 until n) write((v shr (8 * i)) and 255) }
                    write("RIFF".toByteArray()); le(4 + 18 + body.size, 4); write("WEBP".toByteArray())
                    write("VP8X".toByteArray()); le(10, 4); write(0x10); le(0, 3); le(w - 1, 3); le(h - 1, 3)
                    write(body)
                }.toByteArray()
                val bmp = BitmapFactory.decodeByteArray(still, 0, still.size, BitmapFactory.Options().apply { inPremultiplied = false })
                assertNotNull("frame $index didn't decode", bmp)
                val px = IntArray(w * h)
                bmp!!.getPixels(px, 0, w, 0, 0, w, h)
                for (yy in 0 until h) for (xx in 0 until w) {
                    val s = px[yy * w + xx]
                    val i = (y + yy) * size + x + xx
                    val sa = s ushr 24
                    canvas[i] = when {
                        !blend || sa == 255 -> s
                        sa == 0 -> canvas[i]
                        else -> ((sa + (canvas[i] ushr 24) * (255 - sa) / 255) shl 24) or (s and 0xFFFFFF)
                    }
                }
                onFrame(index++, canvas)
            }
            pos += 8 + chunkSize + (chunkSize and 1)
        }
    }

    @Test
    fun roundedCornersStayTransparent() {
        val src = GifDecoder(gif("opaque.gif").readBytes()) // 400 x 300, opaque everywhere
        val first = IntArray(src.width * src.height)
        src.decode { _, c -> c.copyInto(first); false }
        val report = ArrayList<String>()
        var failed = false
        val modes = listOf<Pair<String, (Int) -> Framing>>(
            "fit" to { bg -> Framing.fit(src.width, src.height, bg, true) },
            "fill" to { bg -> Framing.fill(src.width, src.height, bg, true) },
            "stretch" to { bg -> Framing.stretch(bg, true) },
        )
        for ((mode, make) in modes) for ((bgName, bg) in listOf("none" to 0, "white" to 0xFFFFFFFF.toInt(), "black" to 0xFF000000.toInt())) {
            val f = make(bg)
            // the shape that should be rounded: the whole square with a background, else the GIF's part of it
            val l = if (bg != 0) 0 else maxOf(0, Math.round(f.left * 512))
            val t = if (bg != 0) 0 else maxOf(0, Math.round(f.top * 512))
            val r = if (bg != 0) 511 else minOf(511, Math.round(f.right * 512) - 1)
            val b = if (bg != 0) 511 else minOf(511, Math.round(f.bottom * 512) - 1)
            val corners = listOf((l + 1) to (t + 1), (r - 1) to (t + 1), (l + 1) to (b - 1), (r - 1) to (b - 1))
            val centre = 256 to 256

            val rendered = IntArray(512 * 512)
            AndroidRenderer(f, 512).render(first, src.width, src.height, rendered)
            val renderedCorners = corners.map { (x, y) -> rendered[y * 512 + x] ushr 24 }

            val result = StickerPipeline(src, AndroidRenderer(f, 512), PipelineOptions()).run()
            var worstCorner = 0
            var worstCentre = 255
            var frames = 0
            eachFrame(result.webp, 512) { _, c ->
                frames++
                for ((x, y) in corners) worstCorner = maxOf(worstCorner, c[y * 512 + x] ushr 24)
                worstCentre = minOf(worstCentre, c[centre.second * 512 + centre.first] ushr 24)
            }
            val firstDecoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(result.webp))) { d, _, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val decoderCorners = corners.map { (x, y) -> Color.alpha(firstDecoded.getPixel(x, y)) }

            val gif = GifPipeline(src, AndroidRenderer(f, 512), StickerSettings(app).gifOptions()).run().gif
            val gifFirst = ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(gif))) { d, _, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val gifCorners = corners.map { (x, y) -> Color.alpha(gifFirst.getPixel(x, y)) }

            val ok = renderedCorners.all { it == 0 } && worstCorner == 0 && worstCentre == 255 &&
                decoderCorners.all { it == 0 } && gifCorners.all { it == 0 }
            if (!ok) failed = true
            report.add("$mode/$bgName ${if (ok) "ok" else "BAD"}: shape ($l,$t)-($r,$b), renderer corners $renderedCorners, " +
                "sticker $frames frames worst corner alpha $worstCorner centre $worstCentre, ImageDecoder corners $decoderCorners, GIF corners $gifCorners")
        }
        android.util.Log.i("RoundedTest", report.joinToString("\n"))
        if (failed) fail(report.joinToString("\n"))
    }

    private fun officialSettings() = StickerSettings(app).apply {
        stickerSize = StickerSettings.OFFICIAL_SIZE
        stickerMaxKb = StickerSettings.OFFICIAL_KB
        stickerFps = 25
    }

    @Test
    fun smallStickerFromPreviewAndSendFile() {
        officialSettings()
        // the encoder alone at the smallest size and the largest file size
        val src = GifDecoder(gif("opaque.gif").readBytes())
        val small = StickerPipeline(
            src, AndroidRenderer(Framing.fill(src.width, src.height, 0, true), 150),
            PipelineOptions(size = 150, maxBytes = 1024 * 1024, fps = 30),
        ).run()
        assertEquals("result size", 150L, small.size.toLong())
        checkStickerFile("opaque.gif at 150 px", small.webp, 150, 1024)
        val corner = BitmapFactory.decodeByteArray(small.webp, 0, small.webp.size)
        assertEquals("rounded corner at 150 px", 0L, Color.alpha(corner.getPixel(1, 1)).toLong())

        // the file handed to WhatsApp reads back unchanged through the share provider
        val uri = ShareProvider.shareLoose(app, small.webp, "opaque test")
        assertEquals("share type", "image/webp", app.contentResolver.getType(uri))
        val back = app.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertTrue("shared bytes differ", back.contentEquals(small.webp))
        val intent = WhatsApp.shareIntent(app, uri)
        assertNotNull("share intent", intent.action)

        // the preview's sliders: make it at 150 px / 1024 KB / 30 fps, then make it again
        val latch = CountDownLatch(1)
        instr.runOnMainSync { Session.import(app, listOf(Uri.fromFile(gif("transparent.gif")))) { _, _ -> latch.countDown() } }
        assertTrue("import", latch.await(30, TimeUnit.SECONDS))
        val scenario = ActivityScenario.launch(EditorActivity::class.java)
        var editor: EditorActivity? = null
        scenario.onActivity { editor = it }
        val e = editor!!
        waitFor(30_000, "GIF in the editor") { onMain { e.loaded && e.createButton.isEnabled } }
        val monitor = instr.addMonitor(PreviewActivity::class.java.name, null, false)
        instr.runOnMainSync { e.createButton.performClick() }
        val p = monitor.waitForActivityWithTimeout(30_000) as PreviewActivity?
        instr.removeMonitor(monitor)
        assertNotNull("preview didn't open", p)
        waitFor(180_000, "first sticker") { p!!.stickerReady }
        assertEquals("first sticker at the official size", 512L, p!!.sticker!!.size.toLong())
        val remakeEnabled = onMain {
            p.sizeBar.progress = 0
            p.kbBar.progress = p.kbBar.max
            p.fpsBar.progress = p.fpsBar.max
            p.remakeButton.isEnabled
        }
        assertTrue("Make again enabled after moving the sliders", remakeEnabled)
        instr.runOnMainSync { p.remakeButton.performClick() }
        waitFor(180_000, "sticker made again") { p.stickerReady && p.sticker?.size == 150 }
        checkStickerFile("preview at 150 px", p.sticker!!.webp, 150, 1024)
        assertEquals("slider value saved", 150L, StickerSettings(app).stickerSize.toLong())
        assertTrue("Send enabled", onMain { p.sendButton.isEnabled })
        instr.runOnMainSync { p.discardButton.performClick() }
        waitFor(15_000, "editor to close") { onMain { e.isFinishing || e.isDestroyed } }
        try {
            scenario.close()
        } catch (_: NullPointerException) {
            // the editor closed itself; androidx.test can't tidy up a finished activity
        }
        officialSettings()
    }

    @Test
    fun makePackAndReadItLikeWhatsApp() {
        officialSettings()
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
