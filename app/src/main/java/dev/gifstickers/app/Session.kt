package dev.gifstickers.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import dev.gifstickers.app.core.Framing
import java.io.File
import java.util.concurrent.Executors

/**
 * The GIFs being worked on: picked or shared GIFs are copied in, then the editor and
 * preview go through them one at a time.
 */
object Session {
    class Item(val file: File, val name: String) {
        /** The squaring chosen in the editor, kept when going back from the preview. */
        var framing: Framing? = null
    }

    private const val MAX_INPUT_BYTES = 40L * 1024 * 1024
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayList<Item>()
    private var position = 0

    /** Pack the new stickers go into; null = ask when saving. */
    @Volatile var targetPack: String? = null

    @get:Synchronized
    val current: Item? get() = queue.getOrNull(position)

    /** 1-based position and total, for "2 of 3". */
    @get:Synchronized
    val progress: Pair<Int, Int> get() = (position + 1) to queue.size

    /** Done with the current GIF (saved, discarded or skipped): move to the next one. */
    @Synchronized
    fun advance() {
        current?.file?.delete()
        position++
        if (position >= queue.size) {
            queue.clear()
            position = 0
        }
    }

    @Synchronized
    private fun start(items: List<Item>) {
        for (i in queue) i.file.delete()
        queue.clear()
        queue.addAll(items)
        position = 0
    }

    /**
     * Copies the GIFs into app storage right away (read grants from other apps can end when
     * the calling screen closes), then starts a session with them. [done] runs on the main
     * thread with the number of GIFs imported and any errors.
     */
    fun import(context: Context, uris: List<Uri>, pack: String? = null, done: (Int, List<String>) -> Unit) {
        targetPack = pack
        val app = context.applicationContext
        val resolver = context.contentResolver
        io.execute {
            val items = ArrayList<Item>()
            val errors = ArrayList<String>()
            for (uri in uris) {
                val name = displayName(resolver, uri)
                try {
                    val f = copyToCache(app, resolver, uri)
                    val head = f.inputStream().use { s -> ByteArray(4).also { s.read(it) } }
                    if (String(head, Charsets.US_ASCII) != "GIF8") {
                        f.delete()
                        errors.add("$name isn't a GIF")
                    } else {
                        items.add(Item(f, name))
                    }
                } catch (e: Exception) {
                    errors.add("$name: couldn't read it (${e.message})")
                }
            }
            if (items.isNotEmpty()) start(items)
            main.post { done(items.size, errors) }
        }
    }

    private fun copyToCache(app: Context, resolver: ContentResolver, uri: Uri): File {
        val dir = File(app.cacheDir, "incoming").apply { mkdirs() }
        val f = File.createTempFile("gif", ".gif", dir)
        try {
            val input = resolver.openInputStream(uri) ?: throw IllegalStateException("no data")
            input.use { inp ->
                f.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_INPUT_BYTES) throw IllegalStateException("file is too big")
                        out.write(buf, 0, n)
                    }
                }
            }
            return f
        } catch (e: Exception) {
            f.delete()
            throw e
        }
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String {
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0) c.getString(i)?.let { return it }
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "GIF"
    }
}
