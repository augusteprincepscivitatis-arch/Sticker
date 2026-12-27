package dev.gifstickers.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.UriMatcher
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException

/**
 * The interface WhatsApp reads sticker packs through. Column names and paths are fixed by
 * WhatsApp (see github.com/WhatsApp/stickers, StickerContentProvider.java) and must not change.
 * Unlike the sample app, packs here are dynamic, so paths are matched with wildcards.
 */
class StickerContentProvider : ContentProvider() {

    companion object {
        fun authority(context: Context) = context.packageName + ".stickercontentprovider"

        fun metadataUri(context: Context): Uri =
            Uri.Builder().scheme("content").authority(authority(context)).appendPath(METADATA).build()

        private const val METADATA = "metadata"
        private const val STICKERS = "stickers"
        private const val STICKERS_ASSET = "stickers_asset"

        private const val CODE_ALL = 1
        private const val CODE_ONE = 2
        private const val CODE_STICKERS = 3
        private const val CODE_ASSET = 4

        private val PACK_COLUMNS = arrayOf(
            "sticker_pack_identifier",
            "sticker_pack_name",
            "sticker_pack_publisher",
            "sticker_pack_icon",
            "android_play_store_link",
            "ios_app_download_link",
            "sticker_pack_publisher_email",
            "sticker_pack_publisher_website",
            "sticker_pack_privacy_policy_website",
            "sticker_pack_license_agreement_website",
            "image_data_version",
            "whatsapp_will_not_cache_stickers",
            "animated_sticker_pack",
        )

        private val STICKER_COLUMNS = arrayOf(
            "sticker_file_name",
            "sticker_emoji",
            "sticker_accessibility_text",
            "sticker_sound_file_name",
        )
    }

    private val matcher = UriMatcher(UriMatcher.NO_MATCH)
    private var authority = ""

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        PackStore.init(ctx)
        authority = authority(ctx)
        matcher.addURI(authority, METADATA, CODE_ALL)
        matcher.addURI(authority, "$METADATA/*", CODE_ONE)
        matcher.addURI(authority, "$STICKERS/*", CODE_STICKERS)
        matcher.addURI(authority, "$STICKERS_ASSET/*/*", CODE_ASSET)
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = when (matcher.match(uri)) {
            CODE_ALL -> packCursor(PackStore.all())
            CODE_ONE -> packCursor(listOfNotNull(PackStore.get(uri.lastPathSegment ?: "")))
            CODE_STICKERS -> stickerCursor(PackStore.get(uri.lastPathSegment ?: ""))
            else -> throw IllegalArgumentException("Unknown URI: $uri")
        }
        context?.let { cursor.setNotificationUri(it.contentResolver, uri) }
        return cursor
    }

    private fun packCursor(packs: List<Pack>): MatrixCursor {
        val c = MatrixCursor(PACK_COLUMNS)
        for (p in packs) {
            c.addRow(
                arrayOf<Any?>(
                    p.id, p.name, p.publisher, PackStore.TRAY_FILE,
                    "", "", "", "", "", "",
                    p.version.toString(), 0, 1,
                )
            )
        }
        return c
    }

    private fun stickerCursor(pack: Pack?): MatrixCursor {
        val c = MatrixCursor(STICKER_COLUMNS)
        pack?.stickers?.forEach { s ->
            c.addRow(arrayOf<Any?>(s.file, s.emojis.joinToString(","), null, null))
        }
        return c
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
        if (matcher.match(uri) != CODE_ASSET) throw FileNotFoundException("Unknown URI: $uri")
        val segments = uri.pathSegments
        if (segments.size != 3) throw FileNotFoundException("Bad path: $uri")
        val packId = segments[1]
        val name = segments[2]
        val pack = PackStore.get(packId) ?: throw FileNotFoundException("No pack $packId")
        // Only hand out files that belong to the pack; this also rules out path tricks.
        if (name != PackStore.TRAY_FILE && pack.stickers.none { it.file == name }) {
            throw FileNotFoundException("No file $name in $packId")
        }
        val file = PackStore.file(packId, name)
        if (!file.exists()) throw FileNotFoundException(name)
        return AssetFileDescriptor(
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH,
        )
    }

    override fun getType(uri: Uri): String = when (matcher.match(uri)) {
        CODE_ALL -> "vnd.android.cursor.dir/vnd.$authority.$METADATA"
        CODE_ONE -> "vnd.android.cursor.item/vnd.$authority.$METADATA"
        CODE_STICKERS -> "vnd.android.cursor.dir/vnd.$authority.$STICKERS"
        CODE_ASSET -> if (uri.lastPathSegment == PackStore.TRAY_FILE) "image/png" else "image/webp"
        else -> throw IllegalArgumentException("Unknown URI: $uri")
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
