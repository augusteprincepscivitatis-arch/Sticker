package dev.gifstickers.app

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import java.io.IOException

/** Saves GIFs and stickers to Pictures/GIF Stickers, where galleries, file managers and other apps find them. */
object GifExport {
    const val FOLDER = "Pictures/GIF Stickers"

    fun save(context: Context, gif: ByteArray, source: String) = saveImage(context, gif, base(source) + "_square.gif", "image/gif")

    fun saveWebp(context: Context, webp: ByteArray, source: String, size: Int) =
        saveImage(context, webp, base(source) + "_sticker_${size}px.webp", "image/webp")

    private fun base(source: String) =
        source.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N} _-]"), "_").trim().ifEmpty { "sticker" }.take(60)

    private fun saveImage(context: Context, bytes: ByteArray, name: String, mime: String) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore refused the file")
        resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IOException("can't write $uri")
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }
}
