package pnpc.app.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import pnpc.app.App
import pnpc.app.Messenger
import pnpc.app.Msg
import pnpc.app.Peer
import pnpc.app.RelayService

/** The contact list, with the two ways to get pad: prepare it, then pair in person. */
class MainActivity : Activity() {
    private lateinit var list: ListView
    private lateinit var padInfo: TextView
    private lateinit var empty: TextView
    private var peers: List<Peer> = emptyList()
    private val onChange: (String) -> Unit = { Ui.main.post { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.column(this, 12)
        padInfo = Ui.text(this, "", 14f, dim = true)
        root.addView(padInfo)
        root.addView(Ui.row(
            this,
            Ui.weight(Ui.button(this, "Prepare pad") { startActivity(Intent(this, PrepareActivity::class.java)) }),
            Ui.weight(Ui.button(this, "Add contact in person") { startActivity(Intent(this, PairActivity::class.java)) }),
        ))
        empty = Ui.text(
            this,
            "No contacts yet.\n\n1. Before you meet someone, tap Prepare pad and let your phone generate random data, for example overnight.\n\n" +
                "2. When you meet, both open Add contact in person and connect the phones with a USB-C data cable.\n\n" +
                "Messages are then encrypted with a one-time pad: they stay secret even if P = NP.",
            15f,
        ).apply { setPadding(Ui.dp(this@MainActivity, 8), Ui.dp(this@MainActivity, 24), Ui.dp(this@MainActivity, 8), 0) }
        root.addView(empty)
        list = ListView(this)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            startActivity(Intent(this, ChatActivity::class.java).putExtra("contact", peers[pos].id))
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        Messenger.listen(onChange)
        refresh()
        if (App.store.all().isNotEmpty()) RelayService.start(this)
    }

    override fun onPause() {
        Messenger.unlisten(onChange)
        super.onPause()
    }

    private fun refresh() {
        val c = App.store.contribution
        padInfo.text = "Prepared pad: " + Messenger.padText(c.readyBytes()) + " ready for the next meeting"
        peers = App.store.all()
        empty.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = peers.size
        override fun getItem(position: Int) = peers[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val p = peers[position]
            val box = Ui.column(this@MainActivity, 10)
            val unread = p.unread
            box.addView(Ui.text(this@MainActivity, p.name + (if (unread > 0) "  ($unread new)" else "") + (if (p.status.isNotEmpty()) "  · ${p.status}" else ""), 18f, bold = true))
            val last = App.store.db.last(p.id)
            val preview = when (last?.kind) {
                null -> "No messages yet"
                Msg.TEXT -> (if (last.outgoing) "You: " else "") + last.body
                Msg.PHOTO -> (if (last.outgoing) "You: " else "") + "Photo"
                Msg.VOICE -> (if (last.outgoing) "You: " else "") + "Voice note"
                Msg.FILE -> (if (last.outgoing) "You: " else "") + "File: ${last.name}"
                else -> last.body ?: ""
            }
            box.addView(Ui.text(this@MainActivity, preview.replace('\n', ' ').take(80), 14f))
            if (p.active) box.addView(Ui.text(this@MainActivity, Messenger.timeLeftText(p.core), 12f, dim = true))
            return box
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Settings")
        menu.add(0, 2, 0, "Import packets from a file")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> startActivity(Intent(this, SettingsActivity::class.java))
            2 -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 9)
        }
        return true
    }

    @Deprecated("platform API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 9 && resultCode == RESULT_OK && data?.data != null) {
            startActivity(Intent(this, ImportActivity::class.java).setData(data.data).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }
}
