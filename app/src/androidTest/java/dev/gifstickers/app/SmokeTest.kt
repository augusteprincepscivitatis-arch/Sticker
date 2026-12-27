package dev.gifstickers.app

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
import java.util.Collections

/** Runs on a real Android (emulator in CI): real Bitmap.compress, real decoder, real screens. */
@RunWith(AndroidJUnit4::class)
class SmokeTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val app = instr.targetContext
    private val messages: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val listener = Jobs.Listener { m -> if (m != null) messages.add(m) }

    private fun gif(name: String): File {
        val f = File(app.cacheDir, "test_$name")
        instr.context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    private fun waitFor(ms: Long, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > end) fail("timed out waiting for $what; status=${Jobs.status?.text}; messages=$messages")
            Thread.sleep(250)
        }
    }

    private fun findGrid(v: View): GridView? {
        if (v is GridView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findGrid(v.getChildAt(i))?.let { return it }
        return null
    }

    @Test
    fun pipelineOutputIsAValidAnimatedSticker() {
        for (name in listOf("transparent.gif", "dispose_prev.gif", "long.gif", "static.gif", "opaque.gif")) {
            val r = StickerPipeline(GifDecoder(gif(name).readBytes()), AndroidImageOps(FitMode.FIT, true), PipelineOptions()).run()
            assertTrue("$name is ${r.webp.size} bytes", r.webp.size <= 500 * 1024)
            assertTrue("$name has ${r.frames} frames", r.frames >= 2)
            assertTrue("$name lasts ${r.durationMs} ms", r.durationMs in 16..10_000)
            val out = File(app.cacheDir, "$name.webp").apply { writeBytes(r.webp) }
            val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(out))
            assertTrue("$name decoded as ${d.javaClass.simpleName}", d is AnimatedImageDrawable)
            assertEquals("$name width", 512L, d.intrinsicWidth.toLong())
            assertEquals("$name height", 512L, d.intrinsicHeight.toLong())
        }
    }

    @Test
    fun importThenShowAndRotateList() {
        ResultStore.init(app)
        Jobs.addListener(listener)
        try {
            val before = ResultStore.all().size
            Jobs.enqueue(app, listOf("transparent.gif", "long.gif", "static.gif").map { Uri.fromFile(gif(it)) })
            waitFor(240_000, "3 imports") { ResultStore.all().size >= before + 3 && !Jobs.isBusy() }
        } finally {
            Jobs.removeListener(listener)
        }
        // The results grid is what crashed in the first version.
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            Thread.sleep(3000)
            s.onActivity { a ->
                val grid = findGrid(a.window.decorView)
                assertNotNull("no grid", grid)
                assertTrue("grid is empty", grid!!.childCount > 0)
            }
            s.recreate()
            Thread.sleep(2000)
            s.onActivity { a -> assertTrue("grid empty after recreate", findGrid(a.window.decorView)!!.childCount > 0) }
        }
        ActivityScenario.launch(SettingsActivity::class.java).use { Thread.sleep(1000) }
    }

    @Test
    fun sharedGifGetsImported() {
        ResultStore.init(app)
        Jobs.addListener(listener)
        try {
            val before = ResultStore.all().size
            val share = Intent(Intent.ACTION_SEND)
                .setClass(app, ShareReceiverActivity::class.java)
                .setType("image/gif")
                .putExtra(Intent.EXTRA_STREAM, Uri.fromFile(gif("dispose_prev.gif")))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(share)
            waitFor(120_000, "shared import") { ResultStore.all().size >= before + 1 && !Jobs.isBusy() }
        } finally {
            Jobs.removeListener(listener)
        }
    }
}
