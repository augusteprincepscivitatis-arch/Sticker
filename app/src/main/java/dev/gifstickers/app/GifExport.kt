package dev.gifstickers.app

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import java.io.IOException

/** Saves a GIF to Pictures/GIF Stickers, where galleries and other apps find it. */
object GifExport {
    const val FOLDER = "Pictures/GIF Stickers"

    fun save(context: Context, gif: ByteArray, source: String) {
        val base = source.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N} _-]"), "_").trim().ifEmpty { "sticker" }.take(60)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${base}_square.gif")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/gif")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore refused the file")
        resolver.openOutputStream(uri)?.use { it.write(gif) } ?: throw IOException("can't write $uri")
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }
}
