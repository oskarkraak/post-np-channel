package pnpc.app.ui

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import pnpc.app.App
import pnpc.app.DebugHooks
import pnpc.app.Messenger
import pnpc.app.Peer
import pnpc.app.RelayService
import pnpc.app.usb.AccessoryLink
import pnpc.app.usb.Aoa
import pnpc.core.Contact
import pnpc.core.Link
import pnpc.core.Pairing
import pnpc.core.PairingFailed
import pnpc.core.RelayAddress

/**
 * Pair in person (journey §5.3): connect a USB-C data cable, wait for the copy, compare a code,
 * name the contact. Also used for top-ups (J9) when started from a contact.
 */
class PairActivity : Activity() {
    private val store get() = App.store
    private var topUp: Peer? = null
    private lateinit var usb: UsbManager
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var relayField: EditText
    private lateinit var setup: LinearLayout
    private lateinit var check: LinearLayout
    private lateinit var codeView: TextView
    private lateinit var nameField: EditText
    private lateinit var matchButton: Button
    @Volatile private var link: Link? = null
    @Volatile private var pairing: Pairing? = null
    @Volatile private var running = false
    @Volatile private var finished = false
    private var copied: Pairing.Copied? = null
    private lateinit var askButton: Button
    /** The USB device or accessory whose permission prompt is open, so it is never asked for twice. */
    private var asking: String? = null
    /** Devices or accessories the person refused; asked for again only with [askButton]. */
    private val refused = HashSet<String>()
    /** The device last told to switch to accessory mode, so it is told only once. */
    private var switched: String? = null
    private val poll = object : Runnable {
        override fun run() {
            if (!running && !finished) lookForCable()
            Ui.main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(UsbManager::class.java)
        topUp = intent.getStringExtra("topUp")?.let { store.get(it) }
        title = topUp?.let { "Top up with ${it.name}" } ?: "Add contact in person"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = Ui.column(this)
        setup = Ui.column(this, 0)
        val ready = store.contribution.readyBytes()
        setup.addView(Ui.text(this, "Prepared pad on this phone: ${Messenger.padText(ready)}", 16f, bold = true))
        val minimum = store.contribution.chunkSize
        if (ready < minimum) {
            setup.addView(Ui.text(
                this,
                "Not enough yet: each phone needs at least ${minimum shr 20} MB of prepared pad. Go back, tap Prepare pad, and come back when it's done.",
                15f,
            ).apply { setTextColor(Ui.accent) })
        }
        setup.addView(Ui.text(
            this,
            "1. Open this screen on both phones.\n2. Connect the phones with a USB-C data cable.\n\n" +
                "The pad is copied by cable only: never by radio. If nothing happens, open the USB notification on one phone and choose that it controls USB, or try another cable: many cables only charge.",
            15f,
        ))
        relayField = Ui.edit(this, "Relay address, for example relay.example.org:7443#…", store.lastRelay)
        if (topUp == null) {
            setup.addView(Ui.text(this, "Relay for this chat (one of you enters it; the other phone gets it over the cable):", 14f, dim = true))
            setup.addView(relayField)
        }
        if (DebugHooks.ENABLED) {
            setup.addView(Ui.text(this, "Debug build: pair over the network for emulator tests. Never with real pads.", 12f, dim = true))
            val hostField = Ui.edit(this, "Other device's address (empty: wait for it)", "10.0.2.2")
            setup.addView(hostField)
            setup.addView(Ui.row(
                this,
                Ui.weight(Ui.button(this, "Debug: wait") { startDebug(null) }),
                Ui.weight(Ui.button(this, "Debug: connect") { startDebug(hostField.text.toString().trim()) }),
            ))
        }
        root.addView(setup)
        status = Ui.text(this, "Waiting for the cable…", 16f)
        root.addView(status)
        askButton = Ui.button(this, "Ask for USB access") { askAgain() }.apply { visibility = View.GONE }
        root.addView(askButton)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; visibility = View.GONE }
        root.addView(progress)

        check = Ui.column(this, 0).apply { visibility = View.GONE }
        check.addView(Ui.text(this, "Check code", 16f, bold = true))
        codeView = Ui.text(this, "", 40f, bold = true)
        check.addView(codeView)
        check.addView(Ui.text(this, "Does the other phone show exactly the same code? Only then do both phones hold the same pad.", 15f))
        nameField = Ui.edit(this, "Name for this contact")
        if (topUp == null) check.addView(nameField)
        matchButton = Ui.button(this, "The codes match") { answer(true) }
        check.addView(Ui.row(this, Ui.weight(matchButton), Ui.weight(Ui.button(this, "They differ") { answer(false) })))
        root.addView(check)
        setContentView(Ui.scroll(this, root))

        val filter = IntentFilter(ACTION_PERMISSION).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        Ui.main.post(poll)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        lookForCable()
    }

    override fun onDestroy() {
        Ui.main.removeCallbacks(poll)
        unregisterReceiver(receiver)
        if (!finished) pairing?.cancel("the other person left the pairing screen")
        link?.close()
        super.onDestroy()
    }

    private fun setStatus(s: String) = Ui.main.post { status.text = s }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PERMISSION -> {
                    val key = asking
                    asking = null
                    if (key != null && !intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) refused += key
                }
                // Unplugging starts over: the next connection may be asked for again.
                UsbManager.ACTION_USB_DEVICE_DETACHED, UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    asking = null
                    refused.clear()
                    switched = null
                }
            }
            if (!running) lookForCable()
        }
    }

    private fun permission(): PendingIntent =
        PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERMISSION).setPackage(packageName), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun pnpcAccessory(): UsbAccessory? =
        usb.accessoryList?.firstOrNull { it.manufacturer == Aoa.MANUFACTURER && it.model == Aoa.MODEL }

    /** Host if this phone sees a USB device; accessory if Android reports a PNPC accessory. */
    private fun lookForCable() {
        if (running || finished) return
        askButton.visibility = View.GONE
        val acc: UsbAccessory? = pnpcAccessory()
        if (acc != null) {
            if (!usb.hasPermission(acc)) {
                needPermission(ACCESSORY, androidAsks = true)
                return
            }
            val pfd = usb.openAccessory(acc) ?: run { setStatus("Could not open the USB connection."); return }
            begin(AccessoryLink(pfd), isHost = false)
            return
        }
        val dev: UsbDevice = usb.deviceList.values.firstOrNull() ?: return
        if (!usb.hasPermission(dev)) {
            needPermission(dev.deviceName, androidAsks = Aoa.isAccessory(dev))
            return
        }
        if (!Aoa.isAccessory(dev) && switched == dev.deviceName) return // it is restarting as an accessory
        val conn = usb.openDevice(dev) ?: run { setStatus("Could not open the USB device."); return }
        if (Aoa.isAccessory(dev)) {
            try {
                begin(Aoa.open(conn, dev), isHost = true)
            } catch (e: Exception) {
                conn.close()
                setStatus("USB problem: ${e.message}")
            }
        } else {
            val ok = Aoa.switchToAccessory(conn)
            conn.close()
            if (ok) switched = dev.deviceName
            setStatus(if (ok) "Connecting to the other phone…" else "The connected device isn't a phone that can pair. Is PNPC open on the other phone?")
        }
    }

    /**
     * Gets permission for the USB device or accessory [key] with at most one prompt open at a time.
     * When the manifest names it ([androidAsks]: PNPC's accessory, or a phone in accessory mode),
     * Android itself asks whether to open PNPC, and saying yes grants access, with an option to
     * always allow it. Asking as well would put two prompts on screen, so the app only asks when
     * the person taps [askButton], for example after dismissing Android's prompt.
     */
    private fun needPermission(key: String, androidAsks: Boolean) {
        when {
            asking == key -> setStatus("Allow PNPC to use the USB connection.")
            key in refused -> {
                setStatus("PNPC wasn't allowed to use the USB connection, so the phones can't pair.")
                askButton.visibility = View.VISIBLE
            }
            androidAsks -> {
                setStatus("When Android asks to open PNPC for this connection, tap OK. Tick \"Always\" to skip this next time.")
                askButton.visibility = View.VISIBLE
            }
            else -> request(key)
        }
    }

    private fun request(key: String) {
        val acc = pnpcAccessory()
        val dev = usb.deviceList.values.firstOrNull()
        asking = key
        setStatus("Allow PNPC to use the USB connection.")
        when {
            key == ACCESSORY && acc != null -> usb.requestPermission(acc, permission())
            dev != null && dev.deviceName == key -> usb.requestPermission(dev, permission())
            else -> asking = null
        }
    }

    private fun askAgain() {
        askButton.visibility = View.GONE
        val acc = pnpcAccessory()
        val key = if (acc != null) ACCESSORY else usb.deviceList.values.firstOrNull()?.deviceName ?: return
        refused -= key
        if (asking != key) request(key)
    }

    private fun startDebug(host: String?) {
        if (running) return
        running = true
        setStatus(if (host == null) "Debug: waiting on port ${DebugHooks.PORT}…" else "Debug: connecting to $host…")
        Thread {
            try {
                val l = DebugHooks.tcpLink(host?.ifBlank { null })
                Ui.main.post { begin(l, isHost = host == null) }
            } catch (e: Exception) {
                running = false
                setStatus("Debug link failed: ${e.message}")
            }
        }.start()
    }

    private fun begin(l: Link, isHost: Boolean) {
        running = true
        link = l
        val relayText = relayField.text.toString().trim().ifBlank { null }
        if (relayText != null) {
            try {
                RelayAddress.parse(relayText)
            } catch (e: Exception) {
                setStatus("The relay address isn't valid: ${e.message}")
                l.close()
                running = false
                return
            }
        }
        val t = topUp
        setup.visibility = View.GONE
        progress.visibility = View.VISIBLE
        setStatus("Connected. Copying pad…")
        val p = Pairing(l, isHost, store.contribution, t?.let { it.core.role to it.core.contactTag() }, relayText, { phase, done, total ->
            Ui.main.post {
                progress.progress = if (total > 0) (done * 1000 / total).toInt() else 0
                status.text = (if (phase == "copy") "Copying pad: " else "Checking the copy: ") + "${Messenger.padText(done)} of ${Messenger.padText(total)}"
            }
        })
        pairing = p
        Thread {
            try {
                val c = p.copy()
                copied = c
                Ui.main.post {
                    progress.visibility = View.GONE
                    status.text = "Copied ${Messenger.padText(c.length)}" + (c.relay?.let { "\nRelay: ${RelayAddress.parse(it).endpoint}" } ?: "")
                    codeView.text = c.code
                    check.visibility = View.VISIBLE
                }
            } catch (e: Exception) {
                fail(e)
            }
        }.start()
    }

    private fun answer(match: Boolean) {
        val p = pairing ?: return
        val c = copied ?: return
        val name = nameField.text.toString().trim()
        if (match && topUp == null && name.isEmpty()) {
            Ui.toast(this, "Enter a name for the contact first.")
            return
        }
        check.visibility = View.GONE
        setStatus(if (match) "Waiting for the other phone to confirm…" else "Cancelling…")
        Thread {
            try {
                if (!p.finish(match)) {
                    finished = true
                    setStatus("Cancelled. The copied pad was wiped on this phone. Try again with another cable.")
                    return@Thread
                }
                val t = topUp
                if (t == null) {
                    val dir = store.pendingDir()
                    p.install(Contact.segDir(dir, 0))
                    val core = Contact.create(dir, c.role, c.length, c.chunkSize)
                    val peer = store.add(dir, core, name, c.relay?.let { RelayAddress.parse(it) })
                    Messenger.system(peer, "Paired in person. ${Messenger.padText(c.length)} of pad, check code ${c.code}.")
                    finished = true
                    RelayService.refresh()
                    Ui.main.post {
                        startActivity(Intent(this, ChatActivity::class.java).putExtra("contact", peer.id))
                        finish()
                    }
                } else {
                    p.install(t.core.nextSegmentDir())
                    t.core.addSegment(c.length, c.chunkSize)
                    t.reminded = ""
                    Messenger.system(t, "Topped up in person: ${Messenger.padText(c.length)} more pad, check code ${c.code}.")
                    finished = true
                    RelayService.refresh()
                    Ui.main.post { finish() }
                }
            } catch (e: Exception) {
                fail(e)
            } finally {
                link?.close()
            }
        }.start()
    }

    private fun fail(e: Exception) {
        finished = true
        link?.close()
        val msg = if (e is PairingFailed) e.message else "Pairing failed: ${e.message}"
        // Pad that had started to cross the cable is wiped; the rest stays prepared.
        val left = store.contribution.readyBytes()
        Ui.main.post {
            progress.visibility = View.GONE
            check.visibility = View.GONE
            status.text = "$msg\n\nNo contact was saved. Prepared pad left on this phone: ${Messenger.padText(left)}. " +
                "Close this screen on both phones and start again."
        }
    }

    companion object {
        const val ACTION_PERMISSION = "pnpc.app.USB_PERMISSION"
        private const val ACCESSORY = "accessory"
    }
}
