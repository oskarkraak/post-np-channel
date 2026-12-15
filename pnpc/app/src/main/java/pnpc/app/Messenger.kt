package pnpc.app

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import pnpc.app.call.CallManager
import pnpc.app.ui.ChatActivity
import pnpc.core.Contact
import pnpc.core.Event
import pnpc.core.OutOfPad
import pnpc.core.PacketFile
import pnpc.core.Payload
import pnpc.core.Received
import pnpc.core.RelayAddress
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class App : Application() {
    lateinit var store: Store
        private set

    /** How many of PNPC's screens are on display. */
    @Volatile var visible = 0
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = Store(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "Connection to the relay", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(CH_MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_CALLS, "Calls", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_PAD, "Pad reminders", NotificationManager.IMPORTANCE_DEFAULT))
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) { visible++ }
            override fun onActivityStopped(a: android.app.Activity) { visible-- }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityPostCreated(a: android.app.Activity, b: android.os.Bundle?) { pnpc.app.ui.Ui.fitSystemBars(a) }
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
        Messenger.resendQueued()
        if (store.all().isNotEmpty()) RelayService.start(this)
    }

    companion object {
        lateinit var instance: App
            private set
        val store: Store get() = instance.store

        const val CH_SERVICE = "service"
        const val CH_MESSAGES = "messages"
        const val CH_CALLS = "calls"
        const val CH_PAD = "pad"
    }
}

/** Glue between the security core, the message history, the relay service and the screens. */
object Messenger {
    /** Sends run one at a time, off the main thread. */
    val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "pnpc-send") }
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    /** Files being received: (contact ID, message ID) to (chunks received, chunks in all). */
    val progress = ConcurrentHashMap<Pair<String, Long>, Pair<Int, Int>>()
    /** The chat on screen, whose messages need no notification. */
    @Volatile var visibleChat: String? = null

    private val store get() = App.store

    fun listen(l: (String) -> Unit) = listeners.add(l)
    fun unlisten(l: (String) -> Unit) = listeners.remove(l)
    fun changed(contact: String) = listeners.forEach { it(contact) }

    fun system(p: Peer, text: String) {
        store.db.insert(Msg(0, p.id, store.newMsgId(), false, Msg.SYSTEM, text, null, null, null, 0, 0, System.currentTimeMillis(), Msg.RECEIVED))
        changed(p.id)
    }

    // ---- sending ----

    fun sendText(p: Peer, text: String) {
        val msgId = store.newMsgId()
        store.db.insert(Msg(0, p.id, msgId, true, Msg.TEXT, text, null, null, null, text.length.toLong(), 0, System.currentTimeMillis(), Msg.QUEUED))
        changed(p.id)
        worker.execute { doSend(p, msgId, Msg.TEXT, text, null, null, null, 0) }
    }

    /** Sends a file that is already in the contact's media folder. */
    fun sendFile(p: Peer, kind: Int, file: File, name: String, mime: String, durationMs: Int) {
        val msgId = store.newMsgId()
        store.db.insert(Msg(0, p.id, msgId, true, kind, null, file.path, name, mime, file.length(), durationMs, System.currentTimeMillis(), Msg.QUEUED))
        changed(p.id)
        worker.execute { doSend(p, msgId, kind, null, file, name, mime, durationMs) }
    }

    private fun doSend(p: Peer, msgId: Long, kind: Int, text: String?, file: File?, name: String?, mime: String?, durationMs: Int) {
        try {
            if (kind == Msg.TEXT) {
                p.core.sendText(msgId, text!!)
            } else {
                val k = when (kind) {
                    Msg.PHOTO -> Payload.KIND_PHOTO
                    Msg.VOICE -> Payload.KIND_VOICE
                    else -> Payload.KIND_FILE
                }
                p.core.sendFile(msgId, k, name ?: "file", mime ?: "application/octet-stream", durationMs, file!!)
            }
            store.db.setStatus(p.id, msgId, Msg.SENT)
            RelayService.kick()
        } catch (e: OutOfPad) {
            store.db.setFailed(p.id, msgId)
            system(p, "Not sent: there isn't enough pad left. Meet to top up.")
        } catch (e: Exception) {
            android.util.Log.e("pnpc", "send failed", e)
            store.db.setFailed(p.id, msgId)
            system(p, "Not sent: ${e.message}")
        }
        checkReminders(p)
        changed(p.id)
    }

    /** After a crash, messages that never reached the outbox are sent again with the same ID. */
    fun resendQueued() {
        for (m in store.db.queued()) {
            val p = store.get(m.contact) ?: continue
            if (!p.active) continue
            worker.execute { doSend(p, m.msgId, m.kind, m.body, m.path?.let { File(it) }, m.name, m.mime, m.durationMs) }
        }
    }

    fun sendControl(p: Peer, payload: ByteArray, after: () -> Unit = {}) {
        worker.execute {
            try {
                p.core.sendControl(payload)
                RelayService.kick()
            } catch (e: Exception) {
                android.util.Log.e("pnpc", "control message failed", e)
            }
            after()
        }
    }

    // ---- receiving ----

    private val lastRejectNote = ConcurrentHashMap<String, Long>()

    /** Opens a packet for [p]; the events are stored before this returns. */
    fun receive(p: Peer, packet: ByteArray): Received {
        val r = p.core.receive(packet) { e -> handle(p, e) }
        if (r == Received.REJECTED && p.active) {
            // Design §8.3: say so, but at most once an hour, so junk can't flood the chat.
            val now = System.currentTimeMillis()
            val last = lastRejectNote[p.id] ?: 0L
            if (now - last > 3_600_000L) {
                lastRejectNote[p.id] = now
                system(p, "A message that failed verification was discarded.")
            }
        }
        return r
    }

    private fun handle(p: Peer, e: Event) {
        val now = System.currentTimeMillis()
        when (e) {
            is Event.Text -> {
                if (store.db.insert(Msg(0, p.id, e.msgId, false, Msg.TEXT, e.text, null, null, null, e.text.length.toLong(), 0, now, Msg.RECEIVED))) {
                    notifyMessage(p, e.text)
                }
                changed(p.id)
            }
            is Event.FileReceived -> {
                progress.remove(p.id to e.head.msgId)
                if (!store.db.has(p.id, e.head.msgId, false)) {
                    val safe = e.head.name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80).ifBlank { "file" }
                    val dst = File(store.mediaFor(p), "%016x-%s".format(e.head.msgId, safe))
                    if (!e.file.renameTo(dst)) e.file.copyTo(dst, overwrite = true)
                    val kind = when (e.head.kind) {
                        Payload.KIND_PHOTO -> Msg.PHOTO
                        Payload.KIND_VOICE -> Msg.VOICE
                        else -> Msg.FILE
                    }
                    store.db.insert(Msg(0, p.id, e.head.msgId, false, kind, null, dst.path, e.head.name, e.head.mime, e.head.size, e.head.durationMs, now, Msg.RECEIVED))
                    notifyMessage(p, when (kind) { Msg.PHOTO -> "Photo"; Msg.VOICE -> "Voice note"; else -> "File: ${e.head.name}" })
                }
                changed(p.id)
            }
            is Event.FileProgress -> {
                progress[p.id to e.msgId] = e.have to e.total
                changed(p.id)
            }
            is Event.Delivered -> {
                store.db.setStatus(p.id, e.msgId, Msg.DELIVERED)
                changed(p.id)
            }
            is Event.RelayMoved -> {
                val addr = runCatching { RelayAddress.parse(e.address) }.getOrNull() ?: return
                if (addr != p.relay) {
                    p.oldRelay = p.relay
                    p.oldRelayUntil = now + 30L * 86_400_000L
                    p.relay = addr
                    system(p, "${p.name} moved this chat to the relay ${addr.endpoint}.")
                    RelayService.refresh()
                }
            }
            Event.PeerClosed -> {
                system(p, "${p.name} ended the contact. The pad is wiped on both phones.")
                notifyMessage(p, "Ended the contact")
            }
            is Event.Call -> CallManager.signal(p, e)
            is Event.CallAudio -> CallManager.onAudio(p, e.payload)
            is Event.BlocksReceived -> {}
        }
    }

    // ---- contact actions ----

    fun freeze(p: Peer) {
        worker.execute {
            p.core.freeze()
            system(p, "You froze this contact. Its pad is wiped; only a new meeting restores the chat.")
            RelayService.refresh()
        }
    }

    fun endContact(p: Peer) {
        worker.execute {
            p.closeMailbox = runCatching { p.core.outgoingMailbox() }.getOrNull()
            p.core.endContact()
            system(p, "You ended the contact. The pad is wiped.")
            RelayService.kick()
        }
    }

    fun moveRelay(p: Peer, addr: RelayAddress) {
        worker.execute {
            try {
                p.core.sendControl(Payload.moveRelay(addr.toString()))
                p.oldRelay = p.relay
                p.oldRelayUntil = System.currentTimeMillis() + 30L * 86_400_000L
                p.relay = addr
                store.lastRelay = addr.toString()
                system(p, "You moved this chat to the relay ${addr.endpoint}.")
                RelayService.refresh()
            } catch (e: Exception) {
                system(p, "Could not move the relay: ${e.message}")
            }
        }
    }

    /** Writes this contact's unacknowledged packets to a file for another carrier (design §9.4). */
    fun export(p: Peer, dir: File): File? {
        val items = p.core.outbox()
        if (items.isEmpty()) return null
        val mb = p.closeMailbox ?: p.core.outgoingMailbox()
        val f = File(dir, "pnpc-%d.pnpc".format(System.currentTimeMillis()))
        PacketFile.write(f, items.mapNotNull { runCatching { mb.id to it.bytes() }.getOrNull() })
        return f
    }

    /** Opens packets from a file. Returns (accepted, total). */
    fun import(input: InputStream): Pair<Int, Int> {
        val items = PacketFile.read(input)
        var ok = 0
        val touched = HashSet<Peer>()
        for ((mb, packet) in items) {
            val (p, _) = store.byMailbox(mb) ?: continue
            if (receive(p, packet) == Received.ACCEPTED) ok++
            touched += p
        }
        touched.forEach {
            it.core.commit()
            changed(it.id)
        }
        RelayService.kick()
        return ok to items.size
    }

    // ---- notifications and reminders ----

    private fun notifyMessage(p: Peer, text: String) {
        if (visibleChat == p.id) return
        p.unread = p.unread + 1
        val ctx: Context = App.instance
        val open = PendingIntent.getActivity(
            ctx, p.id.hashCode(), Intent(ctx, ChatActivity::class.java).putExtra("contact", p.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, App.CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(p.name)
            .setContentText(text.take(200))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .build()
        notify(p.id.hashCode(), n)
    }

    fun notify(id: Int, n: Notification) {
        try {
            App.instance.getSystemService(NotificationManager::class.java).notify(id, n)
        } catch (_: SecurityException) {
        }
    }

    /** Reminds the pair to meet when about 6 months and about 1 month of pad remain (journey §5.5). */
    fun checkReminders(p: Peer) {
        if (!p.active) return
        val days = p.core.gauge().daysLeft ?: return
        val level = when {
            days < 31 -> "1m"
            days < 183 -> "6m"
            else -> return
        }
        if (p.reminded.contains(level)) return
        p.reminded = p.reminded + level
        val text = "About ${timePhrase(days)} of pad left with ${p.name} at your current use. " +
            if (level == "1m") "Meet soon to top up." else "Plan a meeting to top up."
        val ctx = App.instance
        val n = Notification.Builder(ctx, App.CH_PAD).setSmallIcon(R.drawable.ic_stat).setContentTitle("Time to meet").setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).build()
        notify(("pad" + p.id).hashCode(), n)
        system(p, text)
    }

    fun padText(bytes: Long): String = when {
        bytes >= 10L shl 30 -> "%.0f GB".format(bytes / 1e9)
        bytes >= 1L shl 30 -> "%.1f GB".format(bytes / 1e9)
        bytes >= 10L shl 20 -> "%.0f MB".format(bytes / 1e6)
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1e6)
        else -> "%.0f KB".format(bytes / 1e3)
    }

    fun timeLeftText(core: Contact): String {
        val g = core.gauge()
        val left = padText(g.sendBytes + g.peerBytes) + " left"
        val d = g.daysLeft ?: return "$left · no use yet"
        if (d > 3650) return "$left · over 10 years at your current use"
        return "$left · about ${timePhrase(d)} at your current use"
    }

    fun timePhrase(d: Double): String = when {
        d > 730 -> "%.0f years".format(d / 365)
        d > 60 -> "%.0f months".format(d / 30.4)
        d > 14 -> "%.0f weeks".format(d / 7)
        d >= 1.5 -> "%.0f days".format(d)
        else -> "a day"
    }
}
