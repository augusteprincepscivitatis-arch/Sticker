package dev.gifstickers.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import dev.gifstickers.app.core.PipelineResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet

class Sticker(
    val file: String,
    val emojis: List<String>,
    val frames: Int,
    val durationMs: Int,
    val bytes: Int,
    val quality: Int,
    val source: String,
)

class Pack(
    /** WhatsApp identifier: letters, digits, _ - . ' and spaces only. */
    val id: String,
    val name: String,
    val publisher: String,
    /** WhatsApp's image_data_version; bumped on every change so it refreshes its copy. */
    val version: Int,
    val stickers: List<Sticker>,
)

/**
 * Sticker packs on disk: files/packs/index.json plus one folder per pack with the .webp
 * stickers and tray.png. Shared by the UI and the content provider WhatsApp reads from.
 */
object PackStore {
    const val MAX_PACKS = 10
    const val MIN_STICKERS = 3
    const val MAX_STICKERS = 30
    const val TRAY_FILE = "tray.png"

    private lateinit var app: Context
    private lateinit var root: File
    private val packs = ArrayList<Pack>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var counter = 0

    @Synchronized
    fun init(context: Context) {
        if (::root.isInitialized) return
        app = context.applicationContext
        root = File(app.filesDir, "packs").apply { mkdirs() }
        load()
    }

    @Synchronized fun all(): List<Pack> = ArrayList(packs)

    @Synchronized fun get(id: String): Pack? = packs.firstOrNull { it.id == id }

    fun file(packId: String, name: String) = File(File(root, packId), name)

    fun trayFile(packId: String) = file(packId, TRAY_FILE)

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    @Synchronized
    fun create(name: String, publisher: String): Pack {
        check(packs.size < MAX_PACKS) { "WhatsApp allows at most $MAX_PACKS packs per app" }
        var id = "pack_" + System.currentTimeMillis()
        while (packs.any { it.id == id }) id += "_"
        val pack = Pack(id, cleanName(name), publisher.take(128), 1, emptyList())
        File(root, id).mkdirs()
        packs.add(pack)
        saveAndNotify()
        return pack
    }

    @Synchronized
    fun rename(id: String, name: String) = update(id) { it.copy(name = cleanName(name)) }

    @Synchronized
    fun setPublisher(id: String, publisher: String) = update(id) { it.copy(publisher = publisher.take(128)) }

    @Synchronized
    fun delete(id: String) {
        packs.removeAll { it.id == id }
        File(root, id).deleteRecursively()
        saveAndNotify()
    }

    @Synchronized
    fun addSticker(packId: String, result: PipelineResult, emoji: String, source: String): Sticker {
        val pack = get(packId) ?: throw IllegalStateException("Pack was deleted")
        check(pack.stickers.size < MAX_STICKERS) { "Pack is full ($MAX_STICKERS stickers max)" }
        val name = "s_${System.currentTimeMillis()}_${counter++}.webp"
        writeAtomically(file(packId, name), result.webp)
        if (pack.stickers.isEmpty() || !trayFile(packId).exists()) {
            val first = Bitmap.createBitmap(result.firstFrame, result.size, result.size, Bitmap.Config.ARGB_8888)
            writeTray(packId, first)
            first.recycle()
        }
        val sticker = Sticker(
            name, Emoji.split(emoji).ifEmpty { listOf("\uD83D\uDE00") }, result.frames, result.durationMs,
            result.webp.size, result.quality, source,
        )
        update(packId) { it.copy(stickers = it.stickers + sticker) }
        return sticker
    }

    @Synchronized
    fun removeSticker(packId: String, fileName: String) {
        update(packId) { p -> p.copy(stickers = p.stickers.filter { it.file != fileName }) }
        file(packId, fileName).delete()
        if (get(packId)?.stickers?.isEmpty() == true) trayFile(packId).delete()
    }

    @Synchronized
    fun setEmojis(packId: String, fileName: String, emojis: List<String>) = update(packId) { p ->
        p.copy(stickers = p.stickers.map {
            if (it.file == fileName) Sticker(it.file, emojis, it.frames, it.durationMs, it.bytes, it.quality, it.source) else it
        })
    }

    /** Makes the given sticker's first frame the pack's tray icon. */
    @Synchronized
    fun useAsTray(packId: String, fileName: String) {
        val src = ImageDecoder.createSource(file(packId, fileName))
        val bmp = ImageDecoder.decodeBitmap(src) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        writeTray(packId, bmp)
        bmp.recycle()
        update(packId) { it }
    }

    /** 96 x 96 PNG, well under WhatsApp's 50 KB tray limit. */
    private fun writeTray(packId: String, firstFrame: Bitmap) {
        val half = Bitmap.createScaledBitmap(firstFrame, 192, 192, true)
        val tray = Bitmap.createScaledBitmap(half, 96, 96, true)
        val bytes = java.io.ByteArrayOutputStream()
        tray.compress(Bitmap.CompressFormat.PNG, 100, bytes)
        if (half !== firstFrame) half.recycle()
        tray.recycle()
        writeAtomically(trayFile(packId), bytes.toByteArray())
    }

    private fun update(id: String, change: (Pack) -> Pack) {
        val i = packs.indexOfFirst { it.id == id }
        if (i < 0) return
        val changed = change(packs[i])
        packs[i] = changed.copy(version = packs[i].version + 1)
        saveAndNotify()
    }

    private fun Pack.copy(
        name: String = this.name,
        publisher: String = this.publisher,
        version: Int = this.version,
        stickers: List<Sticker> = this.stickers,
    ) = Pack(id, name, publisher, version, stickers)

    private fun cleanName(name: String): String = name.trim().ifEmpty { "My stickers" }.take(128)

    private fun saveAndNotify() {
        save()
        try {
            app.contentResolver.notifyChange(StickerContentProvider.metadataUri(app), null)
        } catch (_: Exception) {
        }
        main.post { for (l in listeners) l() }
    }

    private fun save() {
        val arr = JSONArray()
        for (p in packs) {
            val stickers = JSONArray()
            for (s in p.stickers) {
                stickers.put(
                    JSONObject()
                        .put("file", s.file)
                        .put("emojis", JSONArray(s.emojis))
                        .put("frames", s.frames)
                        .put("durationMs", s.durationMs)
                        .put("bytes", s.bytes)
                        .put("quality", s.quality)
                        .put("source", s.source)
                )
            }
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("publisher", p.publisher)
                    .put("version", p.version)
                    .put("stickers", stickers)
            )
        }
        writeAtomically(File(root, "index.json"), JSONObject().put("packs", arr).toString().toByteArray())
    }

    private fun load() {
        val f = AtomicFile(File(root, "index.json"))
        if (!f.baseFile.exists()) return
        try {
            val json = JSONObject(String(f.readFully()))
            val arr = json.getJSONArray("packs")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val sa = o.getJSONArray("stickers")
                val stickers = ArrayList<Sticker>()
                for (j in 0 until sa.length()) {
                    val s = sa.getJSONObject(j)
                    val em = s.getJSONArray("emojis")
                    stickers.add(
                        Sticker(
                            s.getString("file"), List(em.length()) { em.getString(it) }, s.optInt("frames"),
                            s.optInt("durationMs"), s.optInt("bytes"), s.optInt("quality"), s.optString("source"),
                        )
                    )
                }
                packs.add(Pack(o.getString("id"), o.getString("name"), o.getString("publisher"), o.getInt("version"), stickers))
            }
        } catch (e: Exception) {
            android.util.Log.e("PackStore", "index.json unreadable", e)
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
