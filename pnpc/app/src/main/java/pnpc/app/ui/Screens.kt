package pnpc.app.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import pnpc.app.App
import pnpc.app.Messenger
import pnpc.app.Peer
import pnpc.app.RelayService
import pnpc.app.call.CallManager
import pnpc.core.RelayAddress
import java.io.File
import java.text.DateFormat
import java.util.Date

/** A contact's pad, relay and the serious actions: top up, freeze, end (journey §5.5–§5.7). */
class ContactActivity : Activity() {
    private lateinit var peer: Peer
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        peer = App.store.get(intent.getStringExtra("contact") ?: "") ?: run { finish(); return }
        root = Ui.column(this)
        setContentView(Ui.scroll(this, root))
    }

    override fun onResume() {
        super.onResume()
        build()
    }

    private fun build() {
        root.removeAllViews()
        title = peer.name
        val core = peer.core
        root.addView(Ui.title(this, peer.name))
        root.addView(Ui.button(this, "Rename") {
            Ui.ask(this, "Rename", "Name", peer.name, "Save") { if (it.isNotEmpty()) { peer.name = it; build() } }
        })
        if (peer.active) {
            val g = core.gauge()
            root.addView(Ui.title(this, "Pad"))
            root.addView(Ui.text(this, Messenger.timeLeftText(core), 15f))
            root.addView(Ui.text(
                this,
                "For your messages: ${Messenger.padText(g.sendBytes)}\nFor ${peer.name}'s messages: ${Messenger.padText(g.peerBytes)}\n" +
                    "Reserve for arranging a meeting: ${Messenger.padText(g.reserveBytes)}\nUse over the last 30 days: ${Messenger.padText(g.perDay.toLong())} a day\n" +
                    "Pad segments: ${core.segmentCount} · paired ${DateFormat.getDateInstance().format(Date(peer.created))}",
                14f, dim = true,
            ))
            root.addView(Ui.text(this, "When one of you sends more, unused pad moves to that side automatically.", 13f, dim = true))
            root.addView(Ui.button(this, "Top up: meet and add more pad") {
                startActivity(Intent(this, PairActivity::class.java).putExtra("topUp", peer.id))
            })
        }

        root.addView(Ui.title(this, "Relay"))
        root.addView(Ui.text(this, peer.relay?.endpoint ?: "none", 15f))
        peer.relay?.pin?.let { root.addView(Ui.text(this, "Certificate: " + pnpc.core.Hex.encode(it).chunked(4).joinToString(" "), 11f, dim = true)) }
        root.addView(Ui.text(this, "The relay stores encrypted packets until they are delivered. It can't read or change them, but it sees when you message and from which address.", 13f, dim = true))
        if (peer.active) {
            root.addView(Ui.button(this, "Move to another relay") {
                Ui.ask(this, "Move to another relay", "host:port#fingerprint", null, "Move") { text ->
                    try {
                        Messenger.moveRelay(peer, RelayAddress.parse(text))
                        Ui.toast(this, "Moving. ${peer.name}'s phone follows once it gets the message.")
                    } catch (e: Exception) {
                        Ui.toast(this, "Not a valid relay address: ${e.message}")
                    }
                }
            })
        }
        val unsent = core.outbox().size
        root.addView(Ui.button(this, "Export unsent packets ($unsent)") { export() }.apply { isEnabled = unsent > 0 })
        root.addView(Ui.text(this, "If the relay is blocked, send this file any other way, for example by email. ${peer.name} opens it in PNPC.", 13f, dim = true))

        root.addView(Ui.title(this, "Lost phone and ending"))
        if (peer.active) {
            root.addView(Ui.button(this, "Freeze: ${peer.name} lost their phone") {
                Ui.confirm(
                    this, "Freeze ${peer.name}?",
                    "Do this only if ${peer.name} told you in a way you trust that their phone is lost or stolen. The pad is wiped now: no one can read or write as them with it, and only a new meeting restores the chat.",
                    "Freeze",
                ) { Messenger.freeze(peer); finish() }
            })
            root.addView(Ui.button(this, "End this contact") {
                Ui.confirm(this, "End the contact with ${peer.name}?", "Both pads are wiped. The chat history stays on this phone until you delete it.", "End") {
                    Messenger.endContact(peer)
                    finish()
                }
            })
        } else {
            root.addView(Ui.text(this, "This contact is ${peer.status.lowercase()}; its pad is wiped.", 14f))
        }
        root.addView(Ui.button(this, "Delete contact and chat history") {
            Ui.confirm(this, "Delete ${peer.name}?", "The chat history and files are deleted from this phone, and any pad left is wiped. This can't be undone.", "Delete") {
                Messenger.worker.execute {
                    if (peer.active) peer.core.endContact()
                    App.store.delete(peer)
                    RelayService.refresh()
                }
                finishAffinity()
                startActivity(Intent(this, MainActivity::class.java))
            }
        })
    }

    private fun export() {
        Messenger.worker.execute {
            val dir = File(cacheDir, "export").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val f = try { Messenger.export(peer, dir) } catch (e: Exception) { null }
            Ui.main.post { if (f != null) FilesProvider.share(this, f, "application/octet-stream") else Ui.toast(this, "Nothing to export.") }
        }
    }
}

/** Ringing, answering and talking (design §10). */
class CallActivity : Activity() {
    private lateinit var who: TextView
    private lateinit var state: TextView
    private lateinit var answer: Button
    private lateinit var decline: Button
    private lateinit var hangup: Button
    private lateinit var mute: Button
    private lateinit var speaker: Button
    private val onChange: () -> Unit = { Ui.main.post { refresh() } }
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            Ui.main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = Ui.column(this, 32).apply { gravity = Gravity.CENTER_HORIZONTAL }
        who = Ui.text(this, "", 28f, bold = true).apply { gravity = Gravity.CENTER }
        state = Ui.text(this, "", 18f).apply { gravity = Gravity.CENTER }
        root.addView(who)
        root.addView(state)
        root.addView(Ui.text(this, "Encrypted with your one-time pad. A call uses about 16 MB of pad an hour in each direction.", 13f, dim = true).apply { gravity = Gravity.CENTER })
        answer = Ui.button(this, "Answer") { accept() }
        decline = Ui.button(this, "Decline") { CallManager.decline() }
        hangup = Ui.button(this, "Hang up") { CallManager.hangUp() }
        mute = Ui.button(this, "Mute") { CallManager.setMuted(!(CallManager.current?.muted ?: false)) }
        speaker = Ui.button(this, "Speaker") { CallManager.setSpeaker(!(CallManager.current?.speaker ?: false)) }
        root.addView(Ui.row(this, Ui.weight(answer), Ui.weight(decline)))
        root.addView(Ui.row(this, Ui.weight(mute), Ui.weight(speaker)))
        root.addView(Ui.full(hangup))
        setContentView(root)
        if (intent.getBooleanExtra(EXTRA_ANSWER, false)) accept()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_ANSWER, false)) accept()
    }

    companion object {
        const val EXTRA_ANSWER = "answer"
    }

    override fun onResume() {
        super.onResume()
        CallManager.listen(onChange)
        Ui.main.post(tick)
    }

    override fun onPause() {
        CallManager.unlisten(onChange)
        Ui.main.removeCallbacks(tick)
        super.onPause()
    }

    private fun accept() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        CallManager.accept()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) CallManager.accept()
    }

    private fun refresh() {
        val c = CallManager.current
        if (c == null) {
            finish()
            return
        }
        // Set only what changed: this runs every second.
        fun TextView.show(s: String) { if (text.toString() != s) text = s }
        fun View.shown(on: Boolean) { val v = if (on) View.VISIBLE else View.GONE; if (visibility != v) visibility = v }
        who.show(c.peer.name)
        state.show(when (c.state) {
            CallManager.State.CALLING -> "Calling…"
            CallManager.State.RINGING -> "Incoming call"
            CallManager.State.CONNECTING -> "Connecting…"
            CallManager.State.ACTIVE -> CallManager.elapsedText()
        })
        val ringing = c.state == CallManager.State.RINGING
        answer.shown(ringing)
        decline.shown(ringing)
        hangup.shown(!ringing)
        mute.show(if (c.muted) "Unmute" else "Mute")
        speaker.show(if (c.speaker) "Earpiece" else "Speaker")
    }
}

/** Default relay, disappearing messages, battery, version. */
class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Settings"
        val store = App.store
        val root = Ui.column(this)
        root.addView(Ui.title(this, "Default relay"))
        root.addView(Ui.text(
            this,
            "Fills in the relay field when you add a contact, where you can still change it. It becomes the last relay you used. " +
                "Changing it here moves no chat: to move one, open the contact. Each pair uses a relay that one of you, a friend or your organisation runs.",
            13f, dim = true,
        ))
        val relay = Ui.edit(this, "host:port#fingerprint", store.lastRelay)
        root.addView(relay)
        root.addView(Ui.button(this, "Save") {
            val t = relay.text.toString().trim()
            if (t.isEmpty()) {
                store.lastRelay = null
            } else {
                try {
                    store.lastRelay = RelayAddress.parse(t).toString()
                    Ui.toast(this, "Saved.")
                } catch (e: Exception) {
                    Ui.toast(this, "Not a valid relay address: ${e.message}")
                }
            }
        })

        root.addView(Ui.title(this, "Disappearing messages"))
        root.addView(Ui.text(this, "History is only as safe as this phone. You can have messages deleted after a while.", 13f, dim = true))
        val options = listOf("Keep messages" to 0, "After 1 day" to 1, "After 7 days" to 7, "After 30 days" to 30)
        val group = RadioGroup(this)
        options.forEachIndexed { i, (label, days) ->
            group.addView(RadioButton(this).apply { id = 200 + i; text = label; isChecked = store.disappearingDays == days })
        }
        group.setOnCheckedChangeListener { _, id -> store.disappearingDays = options[id - 200].second }
        root.addView(group)

        root.addView(Ui.title(this, "Battery"))
        root.addView(Ui.text(this, "PNPC keeps one connection to the relay open so messages arrive at once without any push service. Allow it to run in the background:", 13f, dim = true))
        val pm = getSystemService(PowerManager::class.java)
        root.addView(Ui.button(this, if (pm.isIgnoringBatteryOptimizations(packageName)) "Background use allowed" else "Allow background use") {
            @Suppress("BatteryLife")
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })

        root.addView(Ui.title(this, "About"))
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        root.addView(Ui.text(
            this,
            "PNPC $version · Post NP communication channel.\nMessages are encrypted with one-time pads exchanged in person and authenticated with Wegman–Carter MACs, so they stay secure even if P = NP.\n\n" +
                "PNPC doesn't update itself. Install updates early, and only from a source you trust: after P = NP, app signatures can be forged.",
            13f, dim = true,
        ))
        setContentView(Ui.scroll(this, root))
    }
}

/** Opens a packet file from another carrier (design §9.4). */
class ImportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri: Uri? = intent.data ?: if (intent.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        } else null
        if (uri == null) {
            finish()
            return
        }
        Messenger.worker.execute {
            var opened = 0
            val text = try {
                val (ok, total) = contentResolver.openInputStream(uri)!!.use { Messenger.import(it) }
                opened = ok
                if (total == 0) "The file has no packets." else "Opened $ok new of $total packets."
            } catch (e: Exception) {
                "This isn't a PNPC packet file."
            }
            Ui.toast(this, text)
            Ui.main.post {
                // Show the chats only when something arrived; otherwise go back to where the person was.
                if (opened > 0 && isTaskRoot) startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
        }
    }
}
