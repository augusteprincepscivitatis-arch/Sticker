package dev.gifstickers.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import dev.gifstickers.app.core.CancelledException
import dev.gifstickers.app.core.GifDecoder
import dev.gifstickers.app.core.GifFormatException
import dev.gifstickers.app.core.StickerPipeline
import dev.gifstickers.app.core.StickerTooBigException
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Background queue that turns GIFs into stickers, one at a time. Lives as long as the app
 * process, so it keeps going when you rotate or leave the screen.
 */
object Jobs {
    class Status(val text: String, val remaining: Int)

    fun interface Listener {
        /** [message] is a one-off note for the user (errors, results), or null for a plain update. */
        fun onJobsChanged(message: String?)
    }

    private const val MAX_INPUT_BYTES = 40L * 1024 * 1024
    private const val MAX_PIXELS = 8_000_000

    private val importer = Executors.newSingleThreadExecutor()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val remaining = AtomicInteger(0)

    @Volatile var status: Status? = null
        private set

    @Volatile private var cancelRequested = false

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)

    fun isBusy(): Boolean = remaining.get() > 0

    fun cancel() {
        cancelRequested = true
    }

    /**
     * Copies the GIFs to private storage right away (read grants from other apps can expire
     * once the calling screen closes), then queues them for conversion.
     */
    fun enqueue(context: Context, uris: List<Uri>, onImported: (() -> Unit)? = null) {
        if (uris.isEmpty()) {
            onImported?.invoke()
            return
        }
        val app = context.applicationContext
        val resolver = context.contentResolver
        cancelRequested = false
        remaining.addAndGet(uris.size)
        status = Status("Importing…", remaining.get())
        post(null)
        importer.execute {
            for (uri in uris) {
                val name = displayName(resolver, uri)
                val copy = try {
                    copyToCache(app, resolver, uri)
                } catch (e: Exception) {
                    finishOne("$name: couldn't read the file")
                    continue
                }
                worker.execute { process(app, copy, name) }
            }
            onImported?.let { main.post(it) }
        }
    }

    private fun process(app: Context, file: File, name: String) {
        var message: String? = null
        try {
            if (cancelRequested) throw CancelledException()
            update("$name: reading")
            val gif = GifDecoder(file.readBytes())
            if (gif.width.toLong() * gif.height > MAX_PIXELS) throw IllegalStateException("GIF is too large (${gif.width}×${gif.height})")

            val settings = StickerSettings(app)
            val ops = AndroidImageOps(settings.fit, settings.rounded)
            val result = StickerPipeline(
                gif, ops, settings.pipelineOptions(),
                onProgress = { update("$name: $it") },
                isCancelled = { cancelRequested },
            ).run()
            val saved = ResultStore.add(result, name)
            message = "$name → ${formatSize(result.webp.size)}, ${result.frames} frames, quality ${result.quality}" +
                if (saved.savedUri != null) " · saved to ${ResultStore.FOLDER}" else " · couldn't save to ${ResultStore.FOLDER}"
        } catch (_: CancelledException) {
            message = null
        } catch (e: GifFormatException) {
            message = "$name: that file isn't a GIF"
        } catch (e: StickerTooBigException) {
            message = "$name: ${e.message}"
        } catch (e: OutOfMemoryError) {
            message = "$name: not enough memory for this GIF"
        } catch (e: Exception) {
            message = "$name: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            file.delete()
        }
        finishOne(message)
    }

    private fun finishOne(message: String?) {
        val left = remaining.decrementAndGet()
        status = if (left > 0) Status(status?.text ?: "", left) else null
        if (left <= 0) cancelRequested = false
        post(message)
    }

    private fun update(text: String) {
        status = Status(text, remaining.get())
        post(null)
    }

    private fun post(message: String?) {
        main.post { for (l in listeners) l.onJobsChanged(message) }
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
