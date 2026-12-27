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
import android.widget.ProgressBar
import android.widget.TextView

/** The whole app: add GIFs, get WhatsApp-ready animated WebP stickers back. */
class MainActivity : Activity() {

    companion object {
        private const val REQ_PICK = 10
    }

    private lateinit var limits: TextView
    private lateinit var hint: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var grid: GridView
    private val adapter = ResultAdapter()

    private val storeListener: () -> Unit = { refresh() }
    private val jobsListener = Jobs.Listener { message ->
        showProgress()
        message?.let { toast(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ResultStore.init(this)
        title = "GIF Stickers"

        val root = vertical()
        limits = label("", 13f, secondary = true).apply { setPadding(dp(16), dp(10), dp(16), dp(2)) }
        root.addView(limits, matchWrap())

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
            "Tap “Add GIFs”, or share GIFs to this app from your gallery, browser or keyboard.\n\n" +
                "Each one comes out as a 512×512 animated WebP, the format WhatsApp stickers use: at most 10 seconds " +
                "and under the size limit, at the best quality that fits. Results are saved to ${ResultStore.FOLDER}.",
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
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> resultMenu(this@MainActivity.adapter.results[pos]) }
        }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val bar = horizontal().apply { setPadding(dp(12), dp(6), dp(12), dp(10)) }
        bar.addView(Button(this).apply {
            text = "Add GIFs"
            setOnClickListener { pickGifs() }
        }, weighted())
        root.addView(bar, matchWrap())
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        ResultStore.addListener(storeListener)
        Jobs.addListener(jobsListener)
        refresh()
        showProgress()
    }

    override fun onPause() {
        super.onPause()
        ResultStore.removeListener(storeListener)
        Jobs.removeListener(jobsListener)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Settings").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == 1) {
            startActivity(Intent(this, SettingsActivity::class.java))
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun refresh() {
        val s = StickerSettings(this)
        limits.text = buildString {
            append("512×512 · max ${s.maxKb} KB · max 10 s · up to ${s.maxFps} fps")
            if (s.maxFrames > 0) append(" · max ${s.maxFrames} frames")
        }
        val results = ResultStore.all()
        adapter.results = results
        adapter.notifyDataSetChanged()
        hint.visibleIf(results.isEmpty())
        grid.visibleIf(results.isNotEmpty())
    }

    private fun showProgress() {
        val s = Jobs.status
        progressRow.visibleIf(s != null)
        if (s != null) progressText.text = if (s.remaining > 1) "${s.text}\n${s.remaining} GIFs left" else s.text
    }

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
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        } else {
            data.data?.let { uris.add(it) }
        }
        Jobs.enqueue(this, uris)
    }

    private fun resultMenu(r: StickerResult) {
        AlertDialog.Builder(this)
            .setTitle("${formatSize(r.bytes)} · ${r.frames} frames · ${formatSeconds(r.durationMs)}")
            .setItems(arrayOf("Share", "Delete")) { _, which ->
                when (which) {
                    0 -> share(r)
                    1 -> AlertDialog.Builder(this)
                        .setMessage("Delete this sticker? This also removes it from ${ResultStore.FOLDER}.")
                        .setPositiveButton("Delete") { _, _ -> ResultStore.delete(r.file) }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            .show()
    }

    private fun share(r: StickerResult) {
        val uri = ShareProvider.uriFor(this, r.file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("image/webp")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("sticker", uri)
        startActivity(Intent.createChooser(send, "Share sticker"))
    }

    private inner class ResultAdapter : BaseAdapter() {
        var results: List<StickerResult> = emptyList()

        override fun getCount() = results.size
        override fun getItem(position: Int) = results[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val r = results[position]
            val cell = (convertView as? ResultCell) ?: ResultCell(this@MainActivity)
            Previews.load(cell.image, ResultStore.file(r.file), dp(140))
            cell.caption.text = "${formatSize(r.bytes)} · ${r.frames}f"
            return cell
        }
    }
}
