package pnpc.app

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import pnpc.app.call.CallManager
import pnpc.app.ui.MainActivity
import pnpc.core.Hex
import pnpc.core.Mailbox
import pnpc.core.OutItem
import pnpc.core.RelayAddress
import pnpc.core.RelayConnection
import pnpc.core.RelayProto
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Keeps one TLS connection open to each relay in use (design §9.3), so messages arrive at once
 * without any push service. Posts the outbox, collects mailboxes, and acknowledges.
 */
class RelayService : Service() {
    private val links = ConcurrentHashMap<String, Link>()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relay-timer") }
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private val store get() = App.store
    @Volatile private var lastStatus = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        startInForeground("Starting…")
        timer.scheduleWithFixedDelay({ guard { flushReceived() } }, 250, 250, TimeUnit.MILLISECONDS)
        timer.scheduleWithFixedDelay({ guard { acks() } }, 2, 2, TimeUnit.SECONDS)
        timer.scheduleWithFixedDelay({ guard { sync(); ping() } }, 1, 60, TimeUnit.SECONDS)
        timer.scheduleWithFixedDelay({ guard { daily() } }, 5, 6 * 3600, TimeUnit.SECONDS)
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                links.values.forEach { it.retryNow() }
            }
        }
        cm.registerDefaultNetworkCallback(cb)
        netCallback = cb
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        timer.execute { guard { sync() } }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        netCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        links.values.forEach { it.stop() }
        links.clear()
        timer.shutdownNow()
        super.onDestroy()
    }

    private fun guard(f: () -> Unit) {
        try {
            f()
        } catch (e: Exception) {
            android.util.Log.e("pnpc", "relay service", e)
        }
    }

    private fun startInForeground(text: String) {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, App.CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("PNPC")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        else startForeground(1, n)
    }

    private fun updateStatus() {
        val up = links.values.count { it.connected }
        val text = when {
            links.isEmpty() -> "No relay in use"
            up == links.size -> "Connected to the relay" + if (links.size > 1) "s" else ""
            else -> "Waiting for the relay ($up of ${links.size} connected)"
        }
        if (text != lastStatus) {
            lastStatus = text
            startInForeground(text)
        }
    }

    /** Opens and closes connections to match the contacts' relays, then subscribes and posts. */
    fun sync() {
        val wanted = HashMap<String, RelayAddress>()
        for (p in store.all()) {
            if (!p.active && p.core.outbox().isEmpty()) continue
            for (r in p.relays()) wanted.putIfAbsent(r.endpoint, r)
        }
        for ((ep, link) in links) {
            if (ep !in wanted) {
                link.stop()
                links.remove(ep)
            }
        }
        for ((ep, addr) in wanted) links.getOrPut(ep) { Link(addr).also { it.start() } }
        links.values.forEach { it.refresh() }
        updateStatus()
    }

    private fun ping() {
        links.values.forEach { it.ping() }
    }

    private fun flushReceived() {
        links.values.forEach { it.flush() }
    }

    private fun acks() {
        var any = false
        for (p in store.all()) {
            if (p.active && p.core.needsAck() && p.core.ackIfNeeded()) any = true
        }
        if (any) links.values.forEach { it.postAll() }
    }

    private fun daily() {
        val days = store.disappearingDays
        if (days > 0) {
            val gone = store.db.expire(System.currentTimeMillis() - days * 86_400_000L)
            gone.forEach { File(it).delete() }
            store.all().forEach { Messenger.changed(it.id) }
        }
        store.all().forEach { Messenger.checkReminders(it) }
        cleanMarkers()
    }

    fun linkFor(addr: RelayAddress): Link? = links[addr.endpoint]

    private fun markerDir(p: Peer) = File(filesDir, "posted/${p.id}").apply { mkdirs() }

    private fun cleanMarkers() {
        for (p in store.all()) {
            val names = p.core.outbox().map { it.file.name }.toSet()
            markerDir(p).listFiles()?.forEach { m -> if (m.name.substringBefore('@') !in names) m.delete() }
        }
    }

    /** One relay connection, reconnected with backoff. */
    inner class Link(@Volatile var address: RelayAddress) : RelayConnection.Listener {
        @Volatile private var conn: RelayConnection? = null
        @Volatile private var running = true
        private val wake = Object()
        private var backoffMs = 2_000L
        private val epHash = Hex.encode(MessageDigest.getInstance("SHA-256").digest(address.endpoint.toByteArray())).take(12)
        private val subscribed = ConcurrentHashMap.newKeySet<String>()
        private val inflight = ConcurrentHashMap<Int, Pair<Peer, OutItem>>()
        private val window = Semaphore(64)
        private val dones = ConcurrentHashMap<String, MutableList<Pair<Mailbox, Long>>>()
        private val poster = Executors.newSingleThreadExecutor { r -> Thread(r, "relay-post") }
        private val control = Executors.newSingleThreadExecutor { r -> Thread(r, "relay-control") }
        @Volatile private var postQueued = false

        val connected: Boolean get() = conn?.connected == true

        fun start() {
            Thread({ loop() }, "relay-link").apply { isDaemon = true; start() }
        }

        fun stop() {
            running = false
            conn?.close()
            retryNow()
            poster.shutdownNow()
            control.shutdown()
        }

        fun retryNow() {
            synchronized(wake) {
                backoffMs = 2_000L
                wake.notifyAll()
            }
        }

        private fun loop() {
            while (running) {
                try {
                    // Use the pinned address if a contact has learned the fingerprint since.
                    store.all().flatMap { it.relays() }.firstOrNull { it == address && it.pin != null }?.let { address = it }
                    val c = RelayConnection(address, this)
                    c.connect()
                    conn = c
                    backoffMs = 2_000L
                    subscribed.clear()
                    inflight.clear()
                    window.drainPermits()
                    window.release(64)
                    updateStatus()
                    refresh()
                    synchronized(wake) { while (running && c.connected) wake.wait(5_000) }
                } catch (e: Exception) {
                    android.util.Log.w("pnpc", "relay ${address.endpoint}: ${e.message}")
                }
                conn = null
                updateStatus()
                if (!running) break
                synchronized(wake) { wake.wait(backoffMs) }
                backoffMs = minOf(backoffMs * 2, 5 * 60_000L)
            }
        }

        private fun peers(): List<Peer> = store.all().filter { p -> p.relays().any { it == address } }

        /** Subscribes to every mailbox the contacts on this relay collect from, then posts. */
        fun refresh() {
            val c = conn ?: return
            if (!c.connected) return
            for (p in peers()) {
                if (!p.active) continue
                for (mb in p.core.incomingMailboxes()) {
                    if (subscribed.add(mb.hex)) {
                        try { c.subscribe(mb) } catch (e: Exception) { subscribed.remove(mb.hex) }
                    }
                }
            }
            postAll()
        }

        fun ping() {
            try { conn?.ping() } catch (_: Exception) {}
        }

        /** Posts everything not yet on this relay, or posted over 30 days ago and still unacknowledged. */
        fun postAll() {
            if (postQueued) return
            postQueued = true
            poster.execute {
                postQueued = false
                guard { postNow() }
            }
        }

        private fun postNow() {
            val c = conn ?: return
            val now = System.currentTimeMillis()
            for (p in peers()) {
                val items = p.core.outbox()
                if (items.isEmpty()) {
                    if (p.core.closed && !p.core.frozen) Messenger.changed(p.id)
                    continue
                }
                val mb = (if (p.core.closed) p.closeMailbox else null) ?: runCatching { p.core.outgoingMailbox() }.getOrNull() ?: continue
                for (item in items) {
                    if (!c.connected) return
                    if (inflight.values.any { it.second.file == item.file }) continue
                    val marker = File(markerDir(p), item.file.name + "@" + epHash)
                    if (marker.exists() && now - marker.lastModified() < REPOST_MS) continue
                    val bytes = try { item.bytes() } catch (_: Exception) { continue }
                    if (!window.tryAcquire(30, TimeUnit.SECONDS)) return
                    try {
                        val req = c.post(mb, bytes)
                        inflight[req] = p to item
                    } catch (e: Exception) {
                        window.release()
                        return
                    }
                }
            }
        }

        override fun onPosted(conn: RelayConnection, req: Int, status: Int) {
            window.release()
            val (p, item) = inflight.remove(req) ?: return
            when (status) {
                RelayProto.OK -> {
                    File(markerDir(p), item.file.name + "@" + epHash).apply { if (!exists()) createNewFile() else setLastModified(System.currentTimeMillis()) }
                    p.core.posted(item)
                    // An ended contact's last packets will never be acknowledged: once stored, they are done.
                    if (p.core.closed) item.file.delete()
                }
                RelayProto.SLOW_DOWN -> timer.schedule({ postAll() }, 5, TimeUnit.SECONDS)
                RelayProto.FULL -> timer.schedule({ postAll() }, 15, TimeUnit.MINUTES)
                else -> android.util.Log.w("pnpc", "relay refused a packet: status $status")
            }
        }

        override fun onMessage(conn: RelayConnection, mailbox: ByteArray, itemId: Long, packet: ByteArray) {
            val found = store.byMailbox(mailbox)
            if (found == null) {
                return
            }
            val (p, mb) = found
            try {
                Messenger.receive(p, packet)
            } catch (e: Exception) {
                // The event couldn't be stored; the relay keeps the packet and sends it again later.
                android.util.Log.e("pnpc", "receive failed", e)
                return
            }
            dones.getOrPut(p.id) { java.util.Collections.synchronizedList(ArrayList()) }.add(mb to itemId)
        }

        /** Saves received state, erases used pad, then lets the relay delete the packets. */
        fun flush() {
            val c = conn
            for ((id, list) in dones) {
                if (list.isEmpty()) continue
                val p = store.get(id) ?: continue
                val batch = synchronized(list) { list.toList().also { list.clear() } }
                p.core.commit()
                if (c != null && c.connected) batch.forEach { (mb, item) -> runCatching { c.done(mb, item) } }
            }
        }

        override fun onSubscribed(conn: RelayConnection, mailbox: ByteArray, status: Int) {
            if (status != RelayProto.OK) android.util.Log.w("pnpc", "relay refused mailbox ${Hex.encode(mailbox)}: $status")
        }

        override fun onPinned(conn: RelayConnection, fingerprint: ByteArray) {
            for (p in store.all()) {
                if (p.relay == address && p.relay?.pin == null) p.relay = address.withPin(fingerprint)
                if (p.oldRelay == address && p.oldRelay?.pin == null) p.oldRelay = address.withPin(fingerprint)
            }
            if (store.lastRelay?.let { runCatching { RelayAddress.parse(it) }.getOrNull() } == address) store.lastRelay = address.withPin(fingerprint).toString()
            address = address.withPin(fingerprint)
        }

        override fun onCallReady(conn: RelayConnection, callId: ByteArray) = CallManager.onRelayReady(callId)
        override fun onCallData(conn: RelayConnection, callId: ByteArray, data: ByteArray) = CallManager.onRelayData(callId, data)
        override fun onCallGone(conn: RelayConnection, callId: ByteArray) = CallManager.onRelayGone(callId)

        override fun onClosed(conn: RelayConnection, error: Throwable?) {
            synchronized(wake) { wake.notifyAll() }
        }

        /** Call control may come from the UI thread, which must not touch the network. */
        fun callJoin(id: ByteArray) = control.execute { runCatching { conn?.callJoin(id) } }
        fun callLeave(id: ByteArray) = control.execute { runCatching { conn?.callLeave(id) } }
        /** From the call's sending thread. */
        fun callData(id: ByteArray, data: ByteArray) = conn?.callData(id, data)
    }

    companion object {
        @Volatile var instance: RelayService? = null
            private set

        const val REPOST_MS = 30L * 86_400_000L

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, RelayService::class.java))
        }

        /** New packets are in an outbox. */
        fun kick() {
            instance?.let { s -> s.links.values.forEach { it.postAll() } } ?: start(App.instance)
        }

        /** Contacts or relays changed. */
        fun refresh() {
            instance?.let { s -> s.timer.execute { s.guard { s.sync() } } } ?: start(App.instance)
        }

        fun link(addr: RelayAddress?): Link? = addr?.let { instance?.linkFor(it) }
    }
}

/** Starts the relay connection after a reboot. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && App.store.all().isNotEmpty()) RelayService.start(context)
    }
}
