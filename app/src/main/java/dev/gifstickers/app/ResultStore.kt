package dev.gifstickers.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.AtomicFile
import android.util.Log
import dev.gifstickers.app.core.PipelineResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet

class StickerResult(
    /** File name inside the app's own storage. */
    val file: String,
    /** Name of the GIF it came from. */
    val source: String,
    val bytes: Int,
    val frames: Int,
    val durationMs: Int,
    val quality: Int,
    /** The copy in Pictures/GIF Stickers, if saving it worked. */
    val savedUri: String?,
)

/**
 * The optimised stickers: kept in app storage (for the list, previews and sharing) with a
 * copy saved to Pictures/GIF Stickers, where galleries and sticker apps can find it.
 */
object ResultStore {
    const val FOLDER = "Pictures/GIF Stickers"

    private lateinit var app: Context
    private lateinit var root: File
    private val results = ArrayList<StickerResult>() // newest first
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var counter = 0

    @Synchronized
    fun init(context: Context) {
        if (::root.isInitialized) return
        app = context.applicationContext
        root = File(app.filesDir, "stickers").apply { mkdirs() }
        load()
    }

    @Synchronized fun all(): List<StickerResult> = ArrayList(results)

    fun file(name: String) = File(root, name)

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    @Synchronized
    fun add(result: PipelineResult, source: String): StickerResult {
        val base = source.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N} _-]"), "_").trim().ifEmpty { "sticker" }.take(60)
        val name = "${System.currentTimeMillis()}_${counter++}.webp"
        writeAtomically(file(name), result.webp)
        val saved = saveToPictures("$base.webp", result.webp)
        val r = StickerResult(name, source, result.webp.size, result.frames, result.durationMs, result.quality, saved?.toString())
        results.add(0, r)
        saveAndNotify()
        return r
    }

    /** Deletes the sticker from the app and its copy in Pictures. */
    @Synchronized
    fun delete(name: String) {
        val r = results.firstOrNull { it.file == name } ?: return
        results.remove(r)
        file(name).delete()
        r.savedUri?.let {
            try {
                app.contentResolver.delete(Uri.parse(it), null, null)
            } catch (e: Exception) {
                Log.w("ResultStore", "couldn't delete gallery copy", e)
            }
        }
        saveAndNotify()
    }

    private fun saveToPictures(displayName: String, bytes: ByteArray): Uri? = try {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/webp")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore refused the file")
        resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IOException("can't write $uri")
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        uri
    } catch (e: Exception) {
        Log.w("ResultStore", "saving to Pictures failed", e)
        null
    }

    private fun saveAndNotify() {
        save()
        main.post { for (l in listeners) l() }
    }

    private fun save() {
        val arr = JSONArray()
        for (r in results) {
            arr.put(
                JSONObject()
                    .put("file", r.file)
                    .put("source", r.source)
                    .put("bytes", r.bytes)
                    .put("frames", r.frames)
                    .put("durationMs", r.durationMs)
                    .put("quality", r.quality)
                    .put("savedUri", r.savedUri ?: "")
            )
        }
        writeAtomically(File(root, "index.json"), JSONObject().put("results", arr).toString().toByteArray())
    }

    private fun load() {
        val f = AtomicFile(File(root, "index.json"))
        if (!f.baseFile.exists()) return
        try {
            val arr = JSONObject(String(f.readFully())).getJSONArray("results")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.getString("file")
                if (!file(name).exists()) continue
                results.add(
                    StickerResult(
                        name, o.optString("source"), o.optInt("bytes"), o.optInt("frames"),
                        o.optInt("durationMs"), o.optInt("quality"), o.optString("savedUri").ifEmpty { null },
                    )
                )
            }
        } catch (e: Exception) {
            Log.e("ResultStore", "index.json unreadable", e)
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val f = AtomicFile(target)
        var out: FileOutputStream? = null
        try {
            out = f.startWrite()
            out.write(bytes)
            f.finishWrite(out)
        } catch (e: IOException) {
            if (out != null) f.failWrite(out)
            throw e
        }
    }
}
