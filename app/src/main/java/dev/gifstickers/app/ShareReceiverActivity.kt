package dev.gifstickers.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView

/** Target for "Share → GIF Stickers" from a gallery, browser or keyboard: asks which pack. */
class ShareReceiverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PackStore.init(this)
        val uris = sharedUris(intent)
        if (uris.isEmpty()) {
            toast("Nothing to add")
            finish()
            return
        }
        title = if (uris.size == 1) "Add GIF to…" else "Add ${uris.size} GIFs to…"

        val packs = PackStore.all().filter { it.stickers.size < PackStore.MAX_STICKERS }
        val col = vertical(dp(16))
        for (p in packs) {
            val room = PackStore.MAX_STICKERS - p.stickers.size
            col.addView(Button(this).apply {
                text = "${p.name}   (${p.stickers.size} stickers)"
                isAllCaps = false
                setOnClickListener { addTo(p.id, uris, room) }
            }, matchWrap())
        }
        if (PackStore.all().size < PackStore.MAX_PACKS) {
            col.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = "+ New pack"
                setOnClickListener {
                    prompt("New pack", "My stickers", "Pack name") { name ->
                        val pack = PackStore.create(name, StickerSettings(this@ShareReceiverActivity).publisher)
                        addTo(pack.id, uris, PackStore.MAX_STICKERS)
                    }
                }
            }, matchWrap())
        } else if (packs.isEmpty()) {
            col.addView(label("All packs are full. Delete a pack or some stickers first.", secondary = true))
        }
        setContentView(ScrollView(this).apply {
            addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }

    private var importing = false

    private fun addTo(packId: String, uris: List<Uri>, room: Int) {
        if (importing) return
        importing = true
        if (uris.size > room) toast("Only $room fit in that pack; the rest were skipped")
        title = "Importing…"
        // The read permission from the sharing app is tied to this screen, so it stays open
        // until the files are copied, then opens the app on that pack (pack list behind it).
        Jobs.enqueue(this, packId, uris.take(room)) {
            startActivities(
                arrayOf(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                    Intent(this, PackActivity::class.java).putExtra(PackActivity.EXTRA_PACK, packId),
                )
            )
            finish()
        }
    }

    private fun sharedUris(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(stream(intent))
        Intent.ACTION_SEND_MULTIPLE -> streams(intent)
        else -> emptyList()
    }

    @Suppress("DEPRECATION")
    private fun stream(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri

    @Suppress("DEPRECATION")
    private fun streams(intent: Intent): List<Uri> =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
        else intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)?.mapNotNull { it as? Uri } ?: emptyList()
}
