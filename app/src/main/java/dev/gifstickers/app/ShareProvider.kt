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

        fun uriFor(context: Context, packId: String, fileName: String): Uri =
            Uri.Builder().scheme("content").authority(authority(context)).appendPath(packId).appendPath(fileName).build()

        private const val LOOSE = "_share"

        fun looseDir(context: Context) = File(context.cacheDir, "share").apply { mkdirs() }

        /** A sticker that isn't in a pack: written to the share folder, readable through this provider. */
        fun shareLoose(context: Context, bytes: ByteArray, name: String): Uri {
            val dir = looseDir(context)
            dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 24 * 3600_000L) it.delete() }
            val safe = name.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60).ifEmpty { "sticker" } + ".webp"
            File(dir, safe).writeBytes(bytes)
            return Uri.Builder().scheme("content").authority(authority(context)).appendPath(LOOSE).appendPath(safe).build()
        }
    }

    override fun onCreate(): Boolean {
        context?.let { PackStore.init(it) }
        return true
    }

    private fun fileFor(uri: Uri): File {
        val s = uri.pathSegments
        if (s.size != 2) throw FileNotFoundException(uri.toString())
        if (s[0] == LOOSE) {
            val dir = looseDir(context!!)
            val f = File(dir, s[1])
            if (f.parentFile?.canonicalPath != dir.canonicalPath || !f.isFile) throw FileNotFoundException(uri.toString())
            return f
        }
        // only files that belong to a pack; this also rules out path tricks
        val pack = PackStore.get(s[0]) ?: throw FileNotFoundException(uri.toString())
        if (pack.stickers.none { it.file == s[1] }) throw FileNotFoundException(uri.toString())
        return PackStore.file(s[0], s[1])
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val f = fileFor(uri)
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        c.addRow(arrayOf<Any?>("sticker_" + f.nameWithoutExtension.removePrefix("s_") + ".webp", f.length()))
        return c
    }

    override fun getType(uri: Uri): String = "image/webp"

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
