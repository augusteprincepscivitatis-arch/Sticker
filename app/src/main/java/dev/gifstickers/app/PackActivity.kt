package dev.gifstickers.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executors

class PackActivity : Activity() {

    companion object {
        const val EXTRA_PACK = "pack"
        private const val REQ_PICK = 10
        private const val REQ_WHATSAPP = 11
    }

    private lateinit var packId: String
    private lateinit var info: TextView
    private lateinit var hint: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var grid: GridView
    private lateinit var addButton: Button
    private lateinit var whatsAppButton: Button
    private val adapter = StickerAdapter()
    private val checker = Executors.newSingleThreadExecutor()
    @Volatile private var addedToWhatsApp = false

    private val storeListener: () -> Unit = { refresh() }
    private val jobsListener = Jobs.Listener { message ->
        showProgress()
        message?.let { toast(it) }
    }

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

        progressRow = horizontal().apply {
            setPadding(dp(16), dp(6), dp(8), dp(6))
            addView(ProgressBar(context).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(22), dp(22)))
            progressText = label("", 14f).apply { setPadding(dp(12), 0, dp(8), 0) }
            addView(progressText, weighted())
            addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                text = "Cancel"
                setOnClickListener { Jobs.cancel() }
            })
        }
        root.addView(progressRow, matchWrap())

        hint = label(
            "Tap “Add GIFs” to pick some, or share GIFs to this app from any other app.\n\n" +
                "Each GIF gets squared to 512×512, trimmed to WhatsApp’s 10 second limit and squeezed under " +
                "the size limit at the best quality that fits. A pack needs at least 3 stickers.",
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
        Jobs.addListener(jobsListener)
        refresh()
        showProgress()
    }

    override fun onPause() {
        super.onPause()
        PackStore.removeListener(storeListener)
        Jobs.removeListener(jobsListener)
    }

    private fun refresh() {
        val pack = PackStore.get(packId) ?: run {
            finish()
            return
        }
        title = pack.name
        val n = pack.stickers.size
        val total = pack.stickers.sumOf { it.bytes }
        info.text = buildString {
            append("$n / ${PackStore.MAX_STICKERS} stickers")
            if (n > 0) append(" · ${formatSize(total)} total")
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

    private fun showProgress() {
        val s = Jobs.status
        val mine = s != null && s.packId == packId
        progressRow.visibleIf(mine)
        if (s != null && mine) {
            progressText.text = if (s.remaining > 1) "${s.text}\n${s.remaining} GIFs left" else s.text
        }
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
        Jobs.enqueue(this, packId, uris.take(room))
    }

    // --- WhatsApp ----------------------------------------------------------------------------

    private fun addToWhatsApp() {
        val pack = PackStore.get(packId) ?: return
        if (pack.stickers.size < PackStore.MIN_STICKERS) {
            toast("WhatsApp needs at least ${PackStore.MIN_STICKERS} stickers in a pack")
            return
        }
        if (Jobs.isBusy(packId)) {
            toast("Wait until the GIFs being converted are done")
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

    // --- single sticker ----------------------------------------------------------------------

    private fun stickerMenu(s: Sticker) {
        val details = "${formatSize(s.bytes)} · ${s.frames} frames · ${formatSeconds(s.durationMs)}"
        val items = arrayOf(
            "Emoji: ${s.emojis.joinToString(" ")}",
            "Use as pack icon",
            "Share",
            "Save to Downloads",
            "Delete",
        )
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
                    3 -> saveToDownloads(s)
                    4 -> AlertDialog.Builder(this)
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

    private fun saveToDownloads(s: Sticker) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "sticker_" + s.file.removePrefix("s_"))
                put(MediaStore.MediaColumns.MIME_TYPE, "image/webp")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GIF Stickers")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("no storage")
            contentResolver.openOutputStream(uri)?.use { out ->
                PackStore.file(packId, s.file).inputStream().use { it.copyTo(out) }
            }
            toast("Saved to Downloads/GIF Stickers")
        } catch (e: Exception) {
            toast("Couldn't save: ${e.message}")
        }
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
                .setMessage("Delete this pack and all its stickers? If it's in WhatsApp, WhatsApp will drop it too.")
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
            val cell = (convertView as? SquareFrame) ?: SquareFrame(this@PackActivity).apply {
                background = roundedBackground(0x10)
                addView(ImageView(context).apply {
                    tag = "img"
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(label("", 11f, secondary = true).apply {
                    tag = "cap"
                    setPadding(dp(6), dp(2), dp(8), dp(4))
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
                addView(label("", 14f).apply {
                    tag = "emoji"
                    setPadding(dp(6), dp(4), 0, 0)
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            }
            Previews.load(cell.findViewWithTag("img"), PackStore.file(packId, s.file), dp(140))
            cell.findViewWithTag<TextView>("cap").text = "${formatSize(s.bytes)} · ${s.frames}f"
            cell.findViewWithTag<TextView>("emoji").text = s.emojis.joinToString("")
            return cell
        }
    }
}
