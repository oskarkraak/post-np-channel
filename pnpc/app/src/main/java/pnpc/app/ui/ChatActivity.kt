package pnpc.app.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface // fine from API 29; the platform bugs it had are older
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.LruCache
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import pnpc.app.App
import pnpc.app.Messenger
import pnpc.app.Msg
import pnpc.app.Peer
import pnpc.app.call.CallManager
import java.io.File
import java.text.DateFormat
import java.util.Date

/** One chat (journey §5.4): text, photos, files, voice notes; costs shown before large sends. */
class ChatActivity : Activity() {
    private lateinit var peer: Peer
    private lateinit var list: ListView
    private lateinit var input: EditText
    private lateinit var bar: LinearLayout
    private lateinit var inactive: TextView
    private lateinit var recordButton: Button
    private var messages: List<Msg> = emptyList()
    private val thumbs = LruCache<String, Bitmap>(24)
    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var recordStart = 0L
    private var player: MediaPlayer? = null
    private var playing: String? = null
    private val onChange: (String) -> Unit = { id -> if (id == peer.id) Ui.main.post { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        peer = App.store.get(intent.getStringExtra("contact") ?: "") ?: run { finish(); return }
        title = peer.name
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list = ListView(this).apply {
            divider = null
            transcriptMode = ListView.TRANSCRIPT_MODE_NORMAL
            isStackFromBottom = true
            adapter = this@ChatActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> open(messages[pos]) }
            setOnItemLongClickListener { _, _, pos, _ -> options(messages[pos]); true }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        inactive = Ui.text(this, "", 14f, dim = true).apply {
            gravity = Gravity.CENTER
            val p = Ui.dp(this@ChatActivity, 12)
            setPadding(p, p, p, p)
        }
        root.addView(inactive)
        input = EditText(this).apply {
            hint = "Message"
            maxLines = 5
        }
        recordButton = Ui.button(this, "🎤") { toggleRecording() }.apply { narrow() }
        bar = Ui.row(
            this,
            Ui.button(this, "+") { attach() }.apply { narrow() },
            recordButton,
            Ui.weight(input),
            Ui.button(this, "Send") { sendText() },
        )
        root.addView(bar)
        setContentView(root)
    }

    /** Icon buttons as narrow as their label, so the text field gets the room. */
    private fun Button.narrow() {
        minWidth = 0
        minimumWidth = 0
        val p = Ui.dp(this@ChatActivity, 14)
        setPadding(p, paddingTop, p, paddingBottom)
    }

    override fun onResume() {
        super.onResume()
        Messenger.visibleChat = peer.id
        Messenger.listen(onChange)
        peer.unread = 0
        refresh()
        if (messages.isNotEmpty()) list.setSelection(messages.size - 1)
    }

    override fun onPause() {
        Messenger.visibleChat = null
        Messenger.unlisten(onChange)
        stopPlayback()
        if (recorder != null) stopRecording(send = false)
        super.onPause()
    }

    private fun refresh() {
        messages = App.store.db.list(peer.id)
        adapter.notifyDataSetChanged()
        val receiving = Messenger.progress.entries.firstOrNull { it.key.first == peer.id }?.value
        actionBar?.subtitle = when {
            !peer.active -> peer.status
            receiving != null -> "Receiving a file: ${receiving.first * 100 / maxOf(1, receiving.second)} %"
            else -> Messenger.timeLeftText(peer.core)
        }
        val active = peer.active
        bar.visibility = if (active) View.VISIBLE else View.GONE
        inactive.visibility = if (active) View.GONE else View.VISIBLE
        inactive.text = when {
            peer.core.frozen -> "This contact is frozen and its pad is wiped. Meet in person to add the contact again."
            peer.core.closed -> "This contact has ended and its pad is wiped. Meet in person to add the contact again."
            else -> ""
        }
        invalidateOptionsMenu()
    }

    // ---- sending ----

    private fun sendText() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        if (t.toByteArray().size > 64 * 241) {
            Ui.toast(this, "That message is too long. Send it as a file instead.")
            return
        }
        input.setText("")
        Messenger.sendText(peer, t)
    }

    private fun attach() {
        AlertDialog.Builder(this).setItems(arrayOf("Photo", "File")) { _, which ->
            val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(if (which == 0) "image/*" else "*/*")
            startActivityForResult(i, if (which == 0) REQ_PHOTO else REQ_FILE)
        }.show()
    }

    @Deprecated("platform API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        Messenger.worker.execute {
            try {
                when (requestCode) {
                    REQ_PHOTO -> preparePhoto(uri)
                    REQ_FILE -> prepareFile(uri)
                }
            } catch (e: Exception) {
                Ui.toast(this, "Could not read that: ${e.message}")
            }
        }
    }

    /** Photos are compressed by default (journey §5.4); re-encoding also drops location data. */
    private fun preparePhoto(uri: Uri) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1600) sample *= 2
        var bmp = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: throw IllegalArgumentException("not an image")
        val rotation = try {
            contentResolver.openInputStream(uri)!!.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        } catch (_: Exception) { 0f }
        val scale = minOf(1f, 1600f / maxOf(bmp.width, bmp.height))
        if (rotation != 0f || scale < 1f) {
            val m = Matrix().apply { postScale(scale, scale); postRotate(rotation) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        val f = File(App.store.mediaFor(peer), "out-%d.jpg".format(System.currentTimeMillis()))
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        Ui.main.post { confirmSend(f, Msg.PHOTO, "photo.jpg", "image/jpeg", 0) }
    }

    private fun prepareFile(uri: Uri) {
        var name = "file"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
        val mime = contentResolver.getType(uri) ?: FilesProvider.mimeOf(name)
        val f = File(App.store.mediaFor(peer), "out-%d-%s".format(System.currentTimeMillis(), name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(60)))
        contentResolver.openInputStream(uri)!!.use { input -> f.outputStream().use { input.copyTo(it) } }
        Ui.main.post { confirmSend(f, Msg.FILE, name, mime, 0) }
    }

    /** Shows the pad cost of a large send before it happens (J11). */
    private fun confirmSend(f: File, kind: Int, name: String, mime: String, durationMs: Int) {
        val cost = peer.core.fileCost(f.length())
        if (!peer.core.canSendFile(f.length())) {
            f.delete()
            AlertDialog.Builder(this).setTitle("Not enough pad").setMessage("This needs ${Messenger.padText(cost)} of pad, more than is left for sending. Meet to top up.").setPositiveButton("OK", null).show()
            return
        }
        val left = peer.core.gauge().sendBytes
        val share = if (left > 0) cost * 100.0 / left else 100.0
        if (cost < (2L shl 20) && share < 0.5) {
            Messenger.sendFile(peer, kind, f, name, mime, durationMs)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Send ${if (kind == Msg.PHOTO) "photo" else name}?")
            .setMessage("This uses ${Messenger.padText(cost)} of your pad with ${peer.name} (%.1f %% of what you have left).".format(share))
            .setPositiveButton("Send") { _, _ -> Messenger.sendFile(peer, kind, f, name, mime, durationMs) }
            .setNegativeButton("Cancel") { _, _ -> f.delete() }
            .show()
    }

    // ---- voice notes: Opus at 24 kbit/s (journey §7) ----

    private fun toggleRecording() {
        if (recorder != null) {
            stopRecording(send = true)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
            return
        }
        val f = File(App.store.mediaFor(peer), "out-%d.ogg".format(System.currentTimeMillis()))
        @Suppress("DEPRECATION")
        val r = if (android.os.Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.OGG)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(48_000)
            r.setAudioEncodingBitRate(24_000)
            r.setOutputFile(f.path)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            Ui.toast(this, "Can't record: ${e.message}")
            return
        }
        recorder = r
        recordFile = f
        recordStart = System.currentTimeMillis()
        recordButton.text = "■ Send"
        input.hint = "Recording… tap ■ to send"
    }

    private fun stopRecording(send: Boolean) {
        val r = recorder ?: return
        recorder = null
        recordButton.text = "🎤"
        input.hint = "Message"
        val ok = try { r.stop(); true } catch (_: Exception) { false }
        r.release()
        val f = recordFile ?: return
        val ms = (System.currentTimeMillis() - recordStart).toInt()
        if (send && ok && ms > 500) confirmSend(f, Msg.VOICE, "voice.ogg", "audio/ogg", ms) else f.delete()
    }

    private fun stopPlayback() {
        player?.release()
        player = null
        playing = null
    }

    // ---- showing ----

    private fun open(m: Msg) {
        val path = m.path ?: return
        val f = File(path)
        if (!f.exists()) return
        when (m.kind) {
            Msg.VOICE -> {
                if (playing == path) {
                    stopPlayback()
                } else {
                    stopPlayback()
                    try {
                        player = MediaPlayer().apply {
                            setDataSource(path)
                            setOnCompletionListener { stopPlayback(); adapter.notifyDataSetChanged() }
                            prepare()
                            start()
                        }
                        playing = path
                    } catch (e: Exception) {
                        Ui.toast(this, "Can't play: ${e.message}")
                    }
                }
                adapter.notifyDataSetChanged()
            }
            else -> FilesProvider.view(this, f, m.mime)
        }
    }

    private fun options(m: Msg) {
        val items = ArrayList<String>()
        if (m.body != null) items += "Copy text"
        items += "Delete from this phone"
        AlertDialog.Builder(this).setItems(items.toTypedArray()) { _, i ->
            when (items[i]) {
                "Copy text" -> getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("message", m.body))
                else -> {
                    App.store.db.delete(m.rowId)
                    m.path?.let { if (!m.outgoing || m.status == Msg.DELIVERED) File(it).delete() }
                    refresh()
                }
            }
        }.show()
    }

    private fun thumb(path: String): Bitmap? {
        thumbs.get(path)?.let { return it }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 480) s *= 2
        val b = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        thumbs.put(path, b)
        return b
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = messages.size
        override fun getItem(position: Int) = messages[position]
        override fun getItemId(position: Int) = messages[position].rowId
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val m = messages[position]
            val ctx = this@ChatActivity
            val outer = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val p = Ui.dp(ctx, 6)
                setPadding(Ui.dp(ctx, 10), p, Ui.dp(ctx, 10), p)
                gravity = when {
                    m.kind == Msg.SYSTEM -> Gravity.CENTER_HORIZONTAL
                    m.outgoing -> Gravity.END
                    else -> Gravity.START
                }
            }
            if (m.kind == Msg.SYSTEM) {
                outer.addView(Ui.text(ctx, m.body ?: "", 13f, dim = true).apply { gravity = Gravity.CENTER })
                return outer
            }
            val bubble = Ui.column(ctx, 10).apply {
                background = Ui.bubble(if (m.outgoing) Color.argb(60, 46, 125, 91) else Color.argb(40, 128, 128, 128), ctx)
            }
            when (m.kind) {
                Msg.TEXT -> bubble.addView(Ui.text(ctx, m.body ?: "", 16f).apply { setTextIsSelectable(false) })
                Msg.PHOTO -> {
                    val b = m.path?.let { thumb(it) }
                    if (b != null) {
                        bubble.addView(ImageView(ctx).apply {
                            setImageBitmap(b)
                            adjustViewBounds = true
                            maxWidth = Ui.dp(ctx, 240)
                            maxHeight = Ui.dp(ctx, 320)
                        })
                    } else {
                        bubble.addView(Ui.text(ctx, "Photo", 16f))
                    }
                }
                Msg.VOICE -> bubble.addView(Ui.text(ctx, (if (playing == m.path) "■ " else "▶ ") + "Voice note %d:%02d".format(m.durationMs / 60000, m.durationMs / 1000 % 60), 16f))
                else -> bubble.addView(Ui.text(ctx, "📄 ${m.name} (${Messenger.padText(m.size)})", 16f))
            }
            val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(m.time))
            val tick = if (!m.outgoing) "" else when (m.status) {
                Msg.QUEUED -> "  …"
                Msg.SENT -> "  ✓"
                Msg.DELIVERED -> "  ✓✓"
                Msg.FAILED -> "  not sent"
                else -> ""
            }
            bubble.addView(Ui.text(ctx, time + tick, 11f, dim = true).apply { gravity = Gravity.END })
            outer.addView(bubble, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return outer
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (peer.active) menu.add(0, 1, 0, "Call").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, 2, 0, "Contact and pad")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> call()
            2 -> startActivity(Intent(this, ContactActivity::class.java).putExtra("contact", peer.id))
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun call() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3)
            return
        }
        if (peer.relay == null) return
        if (CallManager.start(peer)) startActivity(Intent(this, CallActivity::class.java))
        else Ui.toast(this, "A call is already running.")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) return
        when (requestCode) {
            2 -> toggleRecording()
            3 -> call()
        }
    }

    companion object {
        const val REQ_PHOTO = 1
        const val REQ_FILE = 2
    }
}
