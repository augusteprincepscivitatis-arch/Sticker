package dev.gifstickers.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal FileProvider replacement (keeps the app free of AndroidX) for sharing one sticker
 * with another app via a temporary read grant. Not exported.
 */
class ShareProvider : ContentProvider() {

    companion object {
        fun authority(context: Context) = context.packageName + ".share"

        fun uriFor(context: Context, fileName: String): Uri =
            Uri.Builder().scheme("content").authority(authority(context)).appendPath(fileName).build()
    }

    override fun onCreate(): Boolean {
        context?.let { ResultStore.init(it) }
        return true
    }

    private fun resultFor(uri: Uri): Pair<StickerResult, File> {
        val s = uri.pathSegments
        if (s.size != 1) throw FileNotFoundException(uri.toString())
        // Only files the store knows about; also rules out path tricks.
        val r = ResultStore.all().firstOrNull { it.file == s[0] } ?: throw FileNotFoundException(uri.toString())
        return r to ResultStore.file(r.file)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(resultFor(uri).second, ParcelFileDescriptor.MODE_READ_ONLY)

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val (r, f) = resultFor(uri)
        val name = r.source.substringBeforeLast('.').ifEmpty { "sticker" } + "_square.gif"
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        c.addRow(arrayOf<Any?>(name, f.length()))
        return c
    }

    override fun getType(uri: Uri): String = "image/gif"

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
