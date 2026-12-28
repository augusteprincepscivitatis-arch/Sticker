package dev.gifstickers.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** The "Add to WhatsApp" handshake, following WhatsApp's official sample app. */
object WhatsApp {
    private const val CONSUMER = "com.whatsapp"
    private const val BUSINESS = "com.whatsapp.w4b"
    private const val ACTION = "com.whatsapp.intent.action.ENABLE_STICKER_PACK"

    fun isInstalled(context: Context): Boolean =
        installed(context.packageManager, CONSUMER) || installed(context.packageManager, BUSINESS)

    /**
     * Hands one sticker file straight to WhatsApp, outside any pack, so no pack validation
     * applies. WhatsApp itself decides whether it goes out as a sticker or as an image.
     * Without WhatsApp: the system share sheet.
     */
    fun shareIntent(context: Context, uri: Uri): Intent {
        val send = Intent(Intent.ACTION_SEND)
            .setType("image/webp")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri("sticker", uri)
        val pm = context.packageManager
        return when {
            installed(pm, CONSUMER) -> send.setPackage(CONSUMER)
            installed(pm, BUSINESS) -> send.setPackage(BUSINESS)
            else -> Intent.createChooser(send, "Share sticker")
        }
    }

    /** True when the pack is already added in every installed WhatsApp. Call off the main thread. */
    fun isAdded(context: Context, packId: String): Boolean {
        if (!isInstalled(context)) return false
        return try {
            whitelisted(context, packId, CONSUMER) && whitelisted(context, packId, BUSINESS)
        } catch (_: Exception) {
            false
        }
    }

    /** The intent to start with startActivityForResult, or null when WhatsApp isn't installed. */
    fun addIntent(context: Context, pack: Pack): Intent? {
        val pm = context.packageManager
        val hasConsumer = installed(pm, CONSUMER)
        val hasBusiness = installed(pm, BUSINESS)
        if (!hasConsumer && !hasBusiness) return null
        val base = Intent(ACTION)
            .putExtra("sticker_pack_id", pack.id)
            .putExtra("sticker_pack_authority", StickerContentProvider.authority(context))
            .putExtra("sticker_pack_name", pack.name)
        val inConsumer = safeWhitelisted(context, pack.id, CONSUMER)
        val inBusiness = safeWhitelisted(context, pack.id, BUSINESS)
        return when {
            !inConsumer && !inBusiness ->
                if (hasConsumer && hasBusiness) Intent.createChooser(base, "Add to WhatsApp")
                else base.setPackage(if (hasConsumer) CONSUMER else BUSINESS)
            !inConsumer -> base.setPackage(CONSUMER)
            !inBusiness -> base.setPackage(BUSINESS)
            // Already added: sending it again lets WhatsApp pick up changes right away.
            else -> base.setPackage(if (hasConsumer) CONSUMER else BUSINESS)
        }
    }

    private fun safeWhitelisted(context: Context, packId: String, pkg: String) = try {
        whitelisted(context, packId, pkg)
    } catch (_: Exception) {
        false
    }

    private fun whitelisted(context: Context, packId: String, pkg: String): Boolean {
        val pm = context.packageManager
        if (!installed(pm, pkg)) return true // not installed: doesn't count against "added"
        val authority = "$pkg.provider.sticker_whitelist_check"
        pm.resolveContentProvider(authority, PackageManager.GET_META_DATA) ?: return false
        val uri = Uri.Builder().scheme("content").authority(authority).appendPath("is_whitelisted")
            .appendQueryParameter("authority", StickerContentProvider.authority(context))
            .appendQueryParameter("identifier", packId)
            .build()
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getInt(c.getColumnIndexOrThrow("result")) == 1
        }
        return false
    }

    private fun installed(pm: PackageManager, pkg: String): Boolean = try {
        @Suppress("DEPRECATION")
        pm.getApplicationInfo(pkg, 0).enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
