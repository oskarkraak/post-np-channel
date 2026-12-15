package pnpc.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import pnpc.core.Contact
import pnpc.core.Contribution
import pnpc.core.Hex
import pnpc.core.Mailbox
import pnpc.core.RelayAddress
import pnpc.core.SafeFile
import java.io.File
import java.security.SecureRandom
import java.util.Properties

/** A contact as the app sees it: the core's [Contact] plus name, relay and status. */
class Peer(val id: String, val dir: File, val core: Contact) {
    private val metaFile = File(dir, "meta.properties")
    private val props = Properties().apply { if (metaFile.exists()) metaFile.inputStream().use { load(it) } }

    @Synchronized
    private fun get(key: String): String? = props.getProperty(key)

    @Synchronized
    private fun set(key: String, value: String?) {
        if (value == null) props.remove(key) else props.setProperty(key, value)
        val bytes = java.io.ByteArrayOutputStream().also { props.store(it, null) }.toByteArray()
        SafeFile.write(metaFile, bytes)
    }

    var name: String
        get() = get("name") ?: "?"
        set(v) = set("name", v)

    /** The relay this pair posts to. */
    var relay: RelayAddress?
        get() = get("relay")?.let { runCatching { RelayAddress.parse(it) }.getOrNull() }
        set(v) = set("relay", v?.toString())

    /** The relay used before a move; still listened to until [oldRelayUntil]. */
    var oldRelay: RelayAddress?
        get() = get("oldRelay")?.let { runCatching { RelayAddress.parse(it) }.getOrNull() }
        set(v) = set("oldRelay", v?.toString())

    var oldRelayUntil: Long
        get() = get("oldRelayUntil")?.toLongOrNull() ?: 0L
        set(v) = set("oldRelayUntil", v.toString())

    var created: Long
        get() = get("created")?.toLongOrNull() ?: 0L
        set(v) = set("created", v.toString())

    /** Gauge reminders already shown: "6m", "1m". */
    var reminded: String
        get() = get("reminded") ?: ""
        set(v) = set("reminded", v)

    var unread: Int
        get() = get("unread")?.toIntOrNull() ?: 0
        set(v) = set("unread", v.toString())

    /** Where the final "closed" packet goes after the pad is wiped. */
    var closeMailbox: Mailbox?
        get() = get("closeMailbox")?.let { val b = Hex.decode(it); Mailbox(b.copyOfRange(0, 16), b.copyOfRange(16, 32)) }
        set(v) = set("closeMailbox", v?.let { Hex.encode(it.id + it.token) })

    /** Relays to listen on now. */
    fun relays(now: Long = System.currentTimeMillis()): List<RelayAddress> {
        val out = ArrayList<RelayAddress>()
        relay?.let { out += it }
        oldRelay?.let { if (now < oldRelayUntil && it != relay) out += it }
        return out
    }

    val active: Boolean get() = !core.frozen && !core.closed

    val status: String
        get() = when {
            core.frozen -> "Frozen"
            core.closed -> "Ended"
            else -> ""
        }
}

/** Where everything lives, and the list of contacts. */
class Store(private val context: Context) {
    val contactsDir = File(context.filesDir, "contacts").apply { mkdirs() }
    val mediaDir = File(context.filesDir, "media").apply { mkdirs() }
    val contribution = Contribution(File(context.filesDir, "contribution"))
    val prefs = context.getSharedPreferences("pnpc", Context.MODE_PRIVATE)
    val db = MessageDb(context)
    private val peers = LinkedHashMap<String, Peer>()
    private val rnd = SecureRandom()

    init {
        contribution.recover()
        for (d in contactsDir.listFiles().orEmpty().sortedBy { it.name }) {
            if (!File(d, "ledger.bin").exists()) {
                // A pairing that never finished: wipe what is there.
                SafeFile.wipeTree(d)
                continue
            }
            try {
                peers[d.name] = Peer(d.name, d, Contact.open(d))
            } catch (e: Exception) {
                android.util.Log.e("pnpc", "cannot open contact ${d.name}", e)
            }
        }
    }

    @Synchronized
    fun all(): List<Peer> = peers.values.sortedByDescending { db.lastTime(it.id) ?: it.created }

    @Synchronized
    fun get(id: String): Peer? = peers[id]

    @Synchronized
    fun byMailbox(mb: ByteArray): Pair<Peer, Mailbox>? {
        for (p in peers.values) {
            if (!p.active) continue
            val m = p.core.incomingMailboxes().firstOrNull { it.id.contentEquals(mb) } ?: continue
            return p to m
        }
        return null
    }

    fun newId(): String = Hex.encode(ByteArray(8).also { rnd.nextBytes(it) })

    fun newMsgId(): Long {
        while (true) {
            val v = rnd.nextLong()
            if (v != 0L) return v
        }
    }

    /** A folder for a contact being paired; becomes a contact with [add]. */
    fun pendingDir(): File = File(contactsDir, newId())

    @Synchronized
    fun add(dir: File, core: Contact, name: String, relay: RelayAddress?): Peer {
        val p = Peer(dir.name, dir, core)
        p.name = name
        p.relay = relay
        p.created = System.currentTimeMillis()
        peers[p.id] = p
        relay?.let { lastRelay = it.toString() }
        return p
    }

    /** Deletes a contact and its history. Its pad must already be wiped. */
    @Synchronized
    fun delete(p: Peer) {
        peers.remove(p.id)
        p.core.close()
        SafeFile.wipeTree(p.dir)
        File(mediaDir, p.id).deleteRecursively()
        db.deleteContact(p.id)
    }

    fun mediaFor(p: Peer): File = File(mediaDir, p.id).apply { mkdirs() }

    /** The relay address last used, offered when pairing. */
    var lastRelay: String?
        get() = prefs.getString("lastRelay", null)
        set(v) = prefs.edit().putString("lastRelay", v).apply()

    var targetBytes: Long
        get() = prefs.getLong("targetBytes", 8L shl 30)
        set(v) = prefs.edit().putLong("targetBytes", v).apply()

    var disappearingDays: Int
        get() = prefs.getInt("disappearingDays", 0)
        set(v) = prefs.edit().putInt("disappearingDays", v).apply()
}

/** One chat message as stored and shown. */
data class Msg(
    val rowId: Long,
    val contact: String,
    val msgId: Long,
    val outgoing: Boolean,
    val kind: Int,
    val body: String?,
    val path: String?,
    val name: String?,
    val mime: String?,
    val size: Long,
    val durationMs: Int,
    val time: Long,
    val status: Int,
) {
    companion object {
        const val TEXT = 0
        const val PHOTO = 1
        const val FILE = 2
        const val VOICE = 3
        const val SYSTEM = 4

        const val QUEUED = 0
        const val SENT = 1
        const val DELIVERED = 2
        const val FAILED = 3
        const val RECEIVED = 4
    }
}

/** Chat history (design §11): kept by default, optionally deleted after some days. */
class MessageDb(context: Context) : SQLiteOpenHelper(context, "messages.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE messages (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                contact TEXT NOT NULL, msg_id INTEGER NOT NULL, outgoing INTEGER NOT NULL,
                kind INTEGER NOT NULL, body TEXT, path TEXT, name TEXT, mime TEXT,
                size INTEGER NOT NULL DEFAULT 0, duration INTEGER NOT NULL DEFAULT 0,
                time INTEGER NOT NULL, status INTEGER NOT NULL,
                UNIQUE(contact, msg_id, outgoing))""",
        )
        db.execSQL("CREATE INDEX messages_contact ON messages(contact, time)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
        db.execSQL("PRAGMA synchronous=FULL")
    }

    /** Inserts unless the same message is already there; returns false for duplicates. */
    fun insert(m: Msg): Boolean {
        val v = ContentValues().apply {
            put("contact", m.contact); put("msg_id", m.msgId); put("outgoing", if (m.outgoing) 1 else 0)
            put("kind", m.kind); put("body", m.body); put("path", m.path); put("name", m.name); put("mime", m.mime)
            put("size", m.size); put("duration", m.durationMs); put("time", m.time); put("status", m.status)
        }
        return writableDatabase.insertWithOnConflict("messages", null, v, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    fun setStatus(contact: String, msgId: Long, status: Int) {
        writableDatabase.update(
            "messages", ContentValues().apply { put("status", status) },
            "contact=? AND msg_id=? AND outgoing=1 AND status<?", arrayOf(contact, msgId.toString(), status.toString()),
        )
    }

    fun setFailed(contact: String, msgId: Long) {
        writableDatabase.update("messages", ContentValues().apply { put("status", Msg.FAILED) }, "contact=? AND msg_id=? AND outgoing=1", arrayOf(contact, msgId.toString()))
    }

    fun has(contact: String, msgId: Long, outgoing: Boolean): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM messages WHERE contact=? AND msg_id=? AND outgoing=?", arrayOf(contact, msgId.toString(), if (outgoing) "1" else "0")).use { it.moveToFirst() }

    fun list(contact: String, limit: Int = 500): List<Msg> {
        val out = ArrayList<Msg>()
        readableDatabase.rawQuery(
            "SELECT _id, contact, msg_id, outgoing, kind, body, path, name, mime, size, duration, time, status FROM messages WHERE contact=? ORDER BY time DESC, _id DESC LIMIT ?",
            arrayOf(contact, limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out += Msg(
                    c.getLong(0), c.getString(1), c.getLong(2), c.getInt(3) == 1, c.getInt(4), c.getString(5), c.getString(6),
                    c.getString(7), c.getString(8), c.getLong(9), c.getInt(10), c.getLong(11), c.getInt(12),
                )
            }
        }
        return out.reversed()
    }

    /** Outgoing messages that never made it into the outbox, for resending after a crash. */
    fun queued(): List<Msg> {
        val out = ArrayList<Msg>()
        readableDatabase.rawQuery(
            "SELECT _id, contact, msg_id, outgoing, kind, body, path, name, mime, size, duration, time, status FROM messages WHERE outgoing=1 AND status=0 ORDER BY time",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out += Msg(
                    c.getLong(0), c.getString(1), c.getLong(2), true, c.getInt(4), c.getString(5), c.getString(6),
                    c.getString(7), c.getString(8), c.getLong(9), c.getInt(10), c.getLong(11), c.getInt(12),
                )
            }
        }
        return out
    }

    fun last(contact: String): Msg? = list(contact, 1).firstOrNull()

    fun lastTime(contact: String): Long? =
        readableDatabase.rawQuery("SELECT MAX(time) FROM messages WHERE contact=?", arrayOf(contact)).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    fun delete(rowId: Long) {
        writableDatabase.delete("messages", "_id=?", arrayOf(rowId.toString()))
    }

    fun deleteContact(contact: String) {
        writableDatabase.delete("messages", "contact=?", arrayOf(contact))
    }

    /** Disappearing messages: removes messages older than [cutoff]; returns their files. */
    fun expire(cutoff: Long): List<String> {
        val paths = ArrayList<String>()
        readableDatabase.rawQuery("SELECT path FROM messages WHERE time<? AND path IS NOT NULL AND kind<>4", arrayOf(cutoff.toString())).use {
            while (it.moveToNext()) paths += it.getString(0)
        }
        writableDatabase.delete("messages", "time<? AND kind<>4", arrayOf(cutoff.toString()))
        return paths
    }
}
