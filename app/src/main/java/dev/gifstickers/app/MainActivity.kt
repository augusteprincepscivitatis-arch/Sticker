package dev.gifstickers.app

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Launcher screen: the list of sticker packs. */
class MainActivity : Activity() {

    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var statusRow: LinearLayout
    private lateinit var statusText: TextView
    private val adapter = PackAdapter()
    private val added = ConcurrentHashMap<String, Boolean>()
    private val checker = Executors.newSingleThreadExecutor()

    private val storeListener: () -> Unit = { refresh() }
    private val jobsListener = Jobs.Listener { message ->
        showStatus()
        message?.let { toast(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PackStore.init(this)
        title = "GIF Stickers"

        val root = vertical()
        statusRow = horizontal().apply {
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(ProgressBar(context).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(22), dp(22)))
            statusText = label("", 14f, secondary = true).apply { setPadding(dp(12), 0, 0, 0) }
            addView(statusText, weighted())
        }
        root.addView(statusRow, matchWrap())

        empty = label(
            "No packs yet.\n\nTap “New pack”, then add GIFs. You can also share GIFs to this app " +
                "straight from your gallery, browser or keyboard.\n\nWhatsApp needs 3 to 30 stickers per pack.",
            16f, secondary = true,
        ).apply { setPadding(dp(24), dp(32), dp(24), dp(24)) }
        root.addView(empty, matchWrap())

        list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            divider = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            dividerHeight = dp(8)
            setPadding(dp(12), dp(8), dp(12), dp(12))
            clipToPadding = false
            setOnItemClickListener { _, _, pos, _ -> openPack(this@MainActivity.adapter.getItem(pos).id) }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        PackStore.addListener(storeListener)
        Jobs.addListener(jobsListener)
        refresh()
        showStatus()
    }

    override fun onPause() {
        super.onPause()
        PackStore.removeListener(storeListener)
        Jobs.removeListener(jobsListener)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "New pack").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 2, 1, "Settings").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> newPack()
            2 -> startActivity(Intent(this, SettingsActivity::class.java))
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun newPack() {
        if (PackStore.all().size >= PackStore.MAX_PACKS) {
            toast("WhatsApp allows ${PackStore.MAX_PACKS} packs per app. Delete one first.")
            return
        }
        prompt("New pack", "My stickers", "Pack name") { name ->
            val pack = PackStore.create(name, StickerSettings(this).publisher)
            openPack(pack.id)
        }
    }

    private fun openPack(id: String) {
        startActivity(Intent(this, PackActivity::class.java).putExtra(PackActivity.EXTRA_PACK, id))
    }

    private fun refresh() {
        val packs = PackStore.all()
        adapter.packs = packs
        adapter.notifyDataSetChanged()
        empty.visibleIf(packs.isEmpty())
        list.visibleIf(packs.isNotEmpty())
        checker.execute {
            for (p in packs) added[p.id] = WhatsApp.isAdded(this, p.id)
            runOnUiThread { adapter.notifyDataSetChanged() }
        }
    }

    private fun showStatus() {
        val s = Jobs.status
        statusRow.visibleIf(s != null)
        if (s != null) {
            val pack = PackStore.get(s.packId)?.name ?: ""
            statusText.text = buildString {
                append(s.text)
                if (s.remaining > 1) append(" · ${s.remaining} left")
                if (pack.isNotEmpty()) append(" · $pack")
            }
        }
    }

    private inner class PackAdapter : BaseAdapter() {
        var packs: List<Pack> = emptyList()

        override fun getCount() = packs.size
        override fun getItem(position: Int) = packs[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val p = packs[position]
            val row = (convertView as? LinearLayout) ?: horizontal().apply {
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = roundedBackground(0x0D)
                layoutParams = android.widget.AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                addView(ImageView(context).apply { tag = "icon" }, LinearLayout.LayoutParams(dp(56), dp(56)))
                val texts = vertical().apply { setPadding(dp(14), 0, 0, 0) }
                texts.addView(label("", 17f, bold = true).apply { tag = "name" })
                texts.addView(label("", 14f, secondary = true).apply { tag = "info" })
                addView(texts, weighted())
            }
            val icon = row.findViewWithTag<ImageView>("icon")
            val tray = PackStore.trayFile(p.id)
            icon.setImageBitmap(if (tray.exists()) BitmapFactory.decodeFile(tray.absolutePath) else null)
            icon.background = roundedBackground(0x14, 10)
            row.findViewWithTag<TextView>("name").text = p.name
            val n = p.stickers.size
            row.findViewWithTag<TextView>("info").text = when {
                added[p.id] == true -> "$n stickers · in WhatsApp ✓"
                n < PackStore.MIN_STICKERS -> "$n of ${PackStore.MIN_STICKERS} stickers needed"
                else -> "$n stickers · ready to add"
            }
            return row
        }
    }
}
