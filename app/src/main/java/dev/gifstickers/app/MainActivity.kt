package dev.gifstickers.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Home: your sticker packs, and the button to turn GIFs into stickers. */
class MainActivity : Activity() {

    companion object {
        private const val REQ_PICK = 10
    }

    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var importRow: LinearLayout
    private val adapter = PackAdapter()
    private val added = ConcurrentHashMap<String, Boolean>()
    private val checker = Executors.newSingleThreadExecutor()
    private val storeListener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PackStore.init(this)
        title = "GIF Stickers"

        val root = vertical()
        importRow = horizontal().apply {
            setPadding(dp(16), dp(10), dp(16), dp(4))
            addView(ProgressBar(context).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(label("Importing…", 14f).apply { setPadding(dp(12), 0, 0, 0) }, weighted())
        }
        importRow.visibleIf(false)
        root.addView(importRow, matchWrap())

        empty = label(
            "Tap “Add GIFs”, or share GIFs to this app from your gallery, browser or keyboard.\n\n" +
                "Each GIF becomes a WhatsApp sticker at full frame rate: you choose how it's squared, " +
                "see it play, and add it to a pack. Packs go into WhatsApp as they are, without WhatsApp " +
                "converting them again. A pack needs 3 to 30 stickers.",
            15f, secondary = true,
        ).apply { setPadding(dp(24), dp(24), dp(24), dp(24)) }
        root.addView(empty, matchWrap())

        list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(8)
            setPadding(dp(12), dp(8), dp(12), dp(12))
            clipToPadding = false
            setOnItemClickListener { _, _, pos, _ -> openPack(this@MainActivity.adapter.packs[pos].id) }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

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
        PackStore.addListener(storeListener)
        refresh()
    }

    override fun onPause() {
        super.onPause()
        PackStore.removeListener(storeListener)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "New pack").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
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
            openPack(PackStore.create(name, StickerSettings(this).publisher).id)
        }
    }

    private fun openPack(id: String) {
        startActivity(Intent(this, PackActivity::class.java).putExtra(PackActivity.EXTRA_PACK, id))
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
        importRow.visibleIf(true)
        Session.import(this, uris) { count, errors ->
            importRow.visibleIf(false)
            if (errors.isNotEmpty()) toast(errors.joinToString("\n"))
            if (count > 0) startActivity(Intent(this, EditorActivity::class.java))
        }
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

    private class Row(context: android.content.Context) : LinearLayout(context) {
        val icon = ImageView(context)
        val name = context.label("", 17f, bold = true)
        val info = context.label("", 14f, secondary = true)

        init {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(context.dp(12), context.dp(12), context.dp(12), context.dp(12))
            background = context.roundedBackground(0x0D)
            layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            icon.background = context.roundedBackground(0x14, 10)
            addView(icon, LayoutParams(context.dp(56), context.dp(56)))
            val texts = context.vertical().apply { setPadding(context.dp(14), 0, 0, 0) }
            texts.addView(name)
            texts.addView(info)
            addView(texts, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private inner class PackAdapter : BaseAdapter() {
        var packs: List<Pack> = emptyList()

        override fun getCount() = packs.size
        override fun getItem(position: Int) = packs[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val p = packs[position]
            val row = (convertView as? Row) ?: Row(this@MainActivity)
            val tray = PackStore.trayFile(p.id)
            row.icon.setImageBitmap(if (tray.exists()) BitmapFactory.decodeFile(tray.absolutePath) else null)
            row.name.text = p.name
            val n = p.stickers.size
            row.info.text = when {
                added[p.id] == true -> "$n stickers · in WhatsApp ✓"
                n < PackStore.MIN_STICKERS -> "$n of ${PackStore.MIN_STICKERS} stickers needed"
                else -> "$n stickers · ready to add"
            }
            return row
        }
    }
}
