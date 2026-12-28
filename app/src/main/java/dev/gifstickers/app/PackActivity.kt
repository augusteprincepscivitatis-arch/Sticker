package dev.gifstickers.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

/** One sticker pack: its stickers, more GIFs, and Add to WhatsApp. */
class PackActivity : Activity() {

    companion object {
        const val EXTRA_PACK = "pack"
        private const val REQ_PICK = 10
        private const val REQ_WHATSAPP = 11
    }

    internal lateinit var packId: String
    internal lateinit var grid: GridView
    private lateinit var info: TextView
    private lateinit var hint: TextView
    private lateinit var addButton: Button
    internal lateinit var whatsAppButton: Button
    private val adapter = StickerAdapter()
    private val checker = Executors.newSingleThreadExecutor()
    @Volatile private var addedToWhatsApp = false
    private val storeListener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PackStore.init(this)
        val id = intent.getStringExtra(EXTRA_PACK)
        if (id == null || PackStore.get(id) == null) {
            finish()
            return
        }
        packId = id
        actionBar?.setDisplayHomeAsUpEnabled(true)

        val root = vertical()
        info = label("", 14f, secondary = true).apply { setPadding(dp(16), dp(12), dp(16), dp(4)) }
        root.addView(info, matchWrap())

        hint = label(
            "Tap “Add GIFs” to make stickers for this pack. WhatsApp needs at least 3 per pack.",
            15f, secondary = true,
        ).apply { setPadding(dp(24), dp(24), dp(24), dp(24)) }
        root.addView(hint, matchWrap())

        grid = GridView(this).apply {
            numColumns = 3
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(8)
            verticalSpacing = dp(8)
            setPadding(dp(12), dp(8), dp(12), dp(12))
            clipToPadding = false
            adapter = this@PackActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> stickerMenu(this@PackActivity.adapter.stickers[pos]) }
        }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val bar = horizontal().apply { setPadding(dp(12), dp(6), dp(12), dp(10)) }
        addButton = Button(this).apply {
            text = "Add GIFs"
            setOnClickListener { pickGifs() }
        }
        whatsAppButton = Button(this).apply {
            text = "Add to WhatsApp"
            setOnClickListener { addToWhatsApp() }
        }
        bar.addView(addButton, weighted().apply { marginEnd = dp(8) })
        bar.addView(whatsAppButton, weighted())
        root.addView(bar, matchWrap())
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (!::packId.isInitialized) return
        PackStore.addListener(storeListener)
        refresh()
    }

    override fun onPause() {
        super.onPause()
        PackStore.removeListener(storeListener)
    }

    private fun refresh() {
        val pack = PackStore.get(packId) ?: run {
            finish()
            return
        }
        title = pack.name
        val n = pack.stickers.size
        info.text = buildString {
            append("$n / ${PackStore.MAX_STICKERS} stickers")
            if (n > 0) append(" · ${formatSize(pack.stickers.sumOf { it.bytes })} total")
            if (n < PackStore.MIN_STICKERS) append(" · add ${PackStore.MIN_STICKERS - n} more for WhatsApp")
        }
        adapter.stickers = pack.stickers
        adapter.notifyDataSetChanged()
        hint.visibleIf(n == 0)
        grid.visibleIf(n > 0)
        addButton.isEnabled = n < PackStore.MAX_STICKERS
        updateWhatsAppButton()
        checker.execute {
            addedToWhatsApp = WhatsApp.isAdded(this, packId)
            runOnUiThread { updateWhatsAppButton() }
        }
    }

    private fun updateWhatsAppButton() {
        whatsAppButton.text = if (addedToWhatsApp) "Update in WhatsApp" else "Add to WhatsApp"
    }

    // --- adding GIFs -------------------------------------------------------------------------

    private fun pickGifs() {
        val intent = Intent(Intent.ACTION_GET_CONTENT)
            .setType("image/gif")
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            startActivityForResult(intent, REQ_PICK)
        } catch (_: ActivityNotFoundException) {
            toast("No file picker found on this phone")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PICK -> if (resultCode == RESULT_OK && data != null) onPicked(data)
            REQ_WHATSAPP -> onWhatsAppResult(resultCode, data)
        }
    }

    private fun onPicked(data: Intent) {
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        } else {
            data.data?.let { uris.add(it) }
        }
        val room = PackStore.MAX_STICKERS - (PackStore.get(packId)?.stickers?.size ?: 0)
        if (uris.size > room) toast("Only $room more fit in this pack; the rest were skipped")
        Session.import(this, uris.take(room), packId) { count, errors ->
            if (errors.isNotEmpty()) toast(errors.joinToString("\n"))
            if (count > 0) startActivity(Intent(this, EditorActivity::class.java))
        }
    }

    // --- WhatsApp ----------------------------------------------------------------------------

    private fun addToWhatsApp() {
        val pack = PackStore.get(packId) ?: return
        if (pack.stickers.size < PackStore.MIN_STICKERS) {
            toast("WhatsApp needs at least ${PackStore.MIN_STICKERS} stickers in a pack")
            return
        }
        val intent = WhatsApp.addIntent(this, pack)
        if (intent == null) {
            toast("WhatsApp isn't installed")
            return
        }
        try {
            startActivityForResult(intent, REQ_WHATSAPP)
        } catch (_: ActivityNotFoundException) {
            toast("This WhatsApp version can't import sticker packs. Update WhatsApp and try again.")
        }
    }

    private fun onWhatsAppResult(resultCode: Int, data: Intent?) {
        if (resultCode == RESULT_OK) {
            toast("Sticker pack sent to WhatsApp")
            refresh()
            return
        }
        val error = data?.getStringExtra("validation_error")
        if (error != null) {
            AlertDialog.Builder(this)
                .setTitle("WhatsApp rejected the pack")
                .setMessage(error)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    // --- one sticker -------------------------------------------------------------------------

    private fun stickerMenu(s: Sticker) {
        val details = "${formatSize(s.bytes)} · ${s.frames} frames · ${formatSeconds(s.durationMs)}"
        val items = arrayOf("Emoji: ${s.emojis.joinToString(" ")}", "Use as pack icon", "Share", "Delete")
        AlertDialog.Builder(this)
            .setTitle(details)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> prompt("Emoji for this sticker (up to 3)", s.emojis.joinToString(""), "\uD83D\uDE00") {
                        val e = Emoji.split(it)
                        if (e.isEmpty()) toast("Enter at least one emoji") else PackStore.setEmojis(packId, s.file, e)
                    }
                    1 -> try {
                        PackStore.useAsTray(packId, s.file)
                        toast("Pack icon updated")
                    } catch (e: Exception) {
                        toast("Couldn't update the icon: ${e.message}")
                    }
                    2 -> share(s)
                    3 -> AlertDialog.Builder(this)
                        .setMessage("Delete this sticker?")
                        .setPositiveButton("Delete") { _, _ -> PackStore.removeSticker(packId, s.file) }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            .show()
    }

    private fun share(s: Sticker) {
        val uri = ShareProvider.uriFor(this, packId, s.file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("image/webp")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("sticker", uri)
        startActivity(Intent.createChooser(send, "Share sticker"))
    }

    // --- menu --------------------------------------------------------------------------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Rename")
        menu.add(0, 2, 1, "Settings")
        menu.add(0, 3, 2, "Delete pack")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> finish()
            1 -> prompt("Rename pack", PackStore.get(packId)?.name ?: "", "Pack name") { PackStore.rename(packId, it) }
            2 -> startActivity(Intent(this, SettingsActivity::class.java))
            3 -> AlertDialog.Builder(this)
                .setMessage("Delete this pack and all its stickers? If it's in WhatsApp, WhatsApp drops it too.")
                .setPositiveButton("Delete") { _, _ ->
                    PackStore.delete(packId)
                    finish()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private inner class StickerAdapter : BaseAdapter() {
        var stickers: List<Sticker> = emptyList()

        override fun getCount() = stickers.size
        override fun getItem(position: Int) = stickers[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val s = stickers[position]
            // the cell holds its own views (looking them up by tag is what crashed v1)
            val cell = (convertView as? ResultCell) ?: ResultCell(this@PackActivity)
            Previews.load(cell.image, PackStore.file(packId, s.file), dp(140))
            cell.caption.text = "${s.emojis.firstOrNull() ?: ""} ${formatSize(s.bytes)}"
            return cell
        }
    }
}
