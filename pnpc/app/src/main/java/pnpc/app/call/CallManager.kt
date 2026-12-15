package pnpc.app.call

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import pnpc.app.App
import pnpc.app.Messenger
import pnpc.app.Peer
import pnpc.app.R
import pnpc.app.RelayService
import pnpc.app.ui.CallActivity
import pnpc.core.Contact
import pnpc.core.Event
import pnpc.core.Payload
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Voice calls (design §10). A ring goes through the mailbox; then both phones join a call on the
 * relay, which forwards one 160-byte packet per 40 ms in each direction. The rate never changes,
 * so packet timing and size reveal nothing about speech.
 */
object CallManager {
    enum class State { CALLING, RINGING, CONNECTING, ACTIVE }

    class Call(val peer: Peer, val id: ByteArray, val outgoing: Boolean) {
        @Volatile var state = if (outgoing) State.CALLING else State.RINGING
        @Volatile var started = 0L
        @Volatile var muted = false
        @Volatile var speaker = false
    }

    @Volatile var current: Call? = null
        private set
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "call-timer") }
    private var audio: CallAudio? = null
    private var sender: Contact.CallSender? = null
    private var timeout: ScheduledFuture<*>? = null
    private var commits: ScheduledFuture<*>? = null
    private const val RING_MS = 60_000L
    /** A ring older than this by our clock is missed, whatever the two phones' clocks say. */
    private const val STALE_MS = 10 * 60_000L
    /** How long to hold a ring that looks old, in case the caller's end signal follows it. */
    private const val SETTLE_MS = 2_000L
    private const val NOTE_ID = 77

    fun listen(l: () -> Unit) = listeners.add(l)
    fun unlisten(l: () -> Unit) = listeners.remove(l)
    private fun changed() = listeners.forEach { it() }

    private fun same(id: ByteArray) = current?.id?.contentEquals(id) == true

    @Synchronized
    fun start(p: Peer): Boolean {
        if (current != null || !p.active) return false
        val id = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val c = Call(p, id, true)
        current = c
        Messenger.sendControl(p, Payload.call(Payload.CALL_RING, id, System.currentTimeMillis()))
        RelayService.link(p.relay)?.callJoin(id)
        timeout = timer.schedule({ if (current === c && c.state == State.CALLING) end(Payload.END_TIMEOUT, "No answer") }, RING_MS, TimeUnit.MILLISECONDS)
        changed()
        return true
    }

    /** Called while the core holds the contact's lock: handle it on the call thread instead. */
    fun signal(p: Peer, e: Event.Call) {
        timer.execute { onSignal(p, e) }
    }

    @Synchronized
    private fun onSignal(p: Peer, e: Event.Call) {
        when (e.type) {
            Payload.CALL_RING -> {
                // The ring carries the caller's clock, which may differ from ours, so its age only
                // rules out very old rings. A caller who gave up has already sent CALL_END, which
                // follows the ring in order and ends it as missed.
                val age = abs(System.currentTimeMillis() - e.extra)
                if (age > STALE_MS) {
                    Messenger.system(p, "Missed call")
                    return
                }
                if (current != null) {
                    Messenger.sendControl(p, Payload.call(Payload.CALL_END, e.callId, Payload.END_BUSY.toLong()))
                    Messenger.system(p, "Missed call (you were on another call)")
                    return
                }
                val c = Call(p, e.callId, false)
                current = c
                if (age < 10_000L) {
                    showIncoming(c)
                } else {
                    timer.schedule({
                        synchronized(this) { if (current === c && c.state == State.RINGING) showIncoming(c) }
                    }, SETTLE_MS, TimeUnit.MILLISECONDS)
                }
                timeout = timer.schedule({
                    if (current === c && c.state == State.RINGING) finish("Missed call")
                }, RING_MS, TimeUnit.MILLISECONDS)
                changed()
            }
            Payload.CALL_END -> {
                if (!same(e.callId)) return
                val c = current!!
                val text = when {
                    c.state == State.ACTIVE -> null
                    e.extra == Payload.END_DECLINE.toLong() -> "Call declined"
                    e.extra == Payload.END_BUSY.toLong() -> "${p.name} is on another call"
                    c.outgoing -> "Call not answered"
                    else -> "Missed call"
                }
                finish(text)
            }
        }
    }

    private fun showIncoming(c: Call) {
        val ctx = App.instance
        val intent = Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(ctx, 5, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val answer = PendingIntent.getActivity(
            ctx, 7, Intent(intent).putExtra(CallActivity.EXTRA_ANSWER, true), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val decline = PendingIntent.getBroadcast(
            ctx, 8, Intent(ctx, CallActionReceiver::class.java).setAction(CallActionReceiver.DECLINE), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, App.CH_CALLS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(c.peer.name)
            .setContentText("Incoming call")
            .setCategory(Notification.CATEGORY_CALL)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(null, "Decline", decline).build())
            .addAction(Notification.Action.Builder(null, "Answer", answer).build())
            .setOngoing(true)
            .build()
        Messenger.notify(NOTE_ID, n)
        // Android shows a full-screen call only on a locked or dark screen; when PNPC is open, open it directly.
        if (App.instance.visible > 0) runCatching { ctx.startActivity(intent) }
    }

    private fun clearNotification() {
        App.instance.getSystemService(android.app.NotificationManager::class.java).cancel(NOTE_ID)
    }

    @Synchronized
    fun accept() {
        val c = current ?: return
        if (c.state != State.RINGING) return
        c.state = State.CONNECTING
        clearNotification()
        RelayService.link(c.peer.relay)?.callJoin(c.id)
        timeout?.cancel(false)
        timeout = timer.schedule({ if (current === c && c.state == State.CONNECTING) end(Payload.END_HANGUP, "Call failed: the relay didn't connect it") }, 20, TimeUnit.SECONDS)
        changed()
    }

    @Synchronized
    fun decline() {
        val c = current ?: return
        Messenger.sendControl(c.peer, Payload.call(Payload.CALL_END, c.id, Payload.END_DECLINE.toLong()))
        finish("Declined call")
    }

    @Synchronized
    fun hangUp() = end(Payload.END_HANGUP, null)

    @Synchronized
    private fun end(reason: Int, text: String?) {
        val c = current ?: return
        Messenger.sendControl(c.peer, Payload.call(Payload.CALL_END, c.id, reason.toLong()))
        finish(text)
    }

    @Synchronized
    fun onRelayReady(callId: ByteArray) {
        val c = current ?: return
        if (!same(callId) || c.state == State.ACTIVE) return
        if (c.state == State.RINGING) return
        timeout?.cancel(false)
        c.state = State.ACTIVE
        c.started = System.currentTimeMillis()
        val s = c.peer.core.CallSender()
        sender = s
        val link = RelayService.link(c.peer.relay)
        audio = CallAudio(App.instance) { payload ->
            val packet = s.frame(if (c.muted) ByteArray(160) else payload)
            if (packet == null) {
                timer.execute { end(Payload.END_HANGUP, "Call ended: no pad left") }
            } else {
                try { link?.callData(c.id, packet) } catch (_: Exception) {}
            }
        }.also { it.start() }
        // Saving takes the contact's lock for a moment (fsync and erasing), which stalls the 40 ms sender,
        // so save rarely during a call. Sent frames are reserved before use, so this stays crash-safe;
        // received pad is erased at the latest 10 s after use and when the call ends.
        commits = timer.scheduleWithFixedDelay({ runCatching { c.peer.core.commit() } }, 10, 10, TimeUnit.SECONDS)
        // Keeps the microphone while the screen is off. Android may refuse this from the background.
        runCatching { App.instance.startForegroundService(Intent(App.instance, CallService::class.java)) }
        changed()
    }

    fun onRelayData(callId: ByteArray, data: ByteArray) {
        val c = current ?: return
        if (!same(callId) || c.state != State.ACTIVE) return
        try {
            Messenger.receive(c.peer, data)
        } catch (_: Exception) {
        }
    }

    fun onAudio(p: Peer, payload: ByteArray) {
        val c = current ?: return
        if (c.peer.id != p.id || c.state != State.ACTIVE) return
        audio?.play(payload)
    }

    @Synchronized
    fun onRelayGone(callId: ByteArray) {
        if (!same(callId)) return
        val c = current!!
        if (c.state == State.ACTIVE) finish(null)
    }

    fun setSpeaker(on: Boolean) {
        current?.speaker = on
        audio?.speaker(on)
        changed()
    }

    fun setMuted(on: Boolean) {
        current?.muted = on
        changed()
    }

    @Synchronized
    private fun finish(text: String?) {
        val c = current ?: return
        current = null
        timeout?.cancel(false)
        commits?.cancel(false)
        audio?.stop()
        audio = null
        sender?.close()
        sender = null
        RelayService.link(c.peer.relay)?.callLeave(c.id)
        runCatching { c.peer.core.commit() }
        clearNotification()
        App.instance.stopService(Intent(App.instance, CallService::class.java))
        val note = text ?: if (c.started > 0) {
            val s = (System.currentTimeMillis() - c.started) / 1000
            "Call, %d:%02d".format(s / 60, s % 60)
        } else if (c.outgoing) "Cancelled call" else "Call ended before it connected"
        note?.let { Messenger.system(c.peer, it) }
        changed()
    }

    fun elapsedText(): String {
        val c = current ?: return ""
        if (c.started == 0L) return ""
        val s = (System.currentTimeMillis() - c.started) / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }
}

/** The Decline button on the incoming-call notification. */
class CallActionReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DECLINE) CallManager.decline()
    }

    companion object {
        const val DECLINE = "pnpc.app.DECLINE_CALL"
    }
}

/** Keeps the microphone available while a call runs in the background (Android 11 and later). */
class CallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pi = PendingIntent.getActivity(this, 6, Intent(this, CallActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, App.CH_CALLS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Call in progress")
            .setContentText(CallManager.current?.peer?.name ?: "")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(2, n)
        } catch (e: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }
}

/**
 * Call audio: 48 kHz mono, Opus from the platform codec at 30 kbit/s in 20 ms frames, two frames
 * per 160-byte payload ([len][frame][len][frame], zero-padded). One payload leaves every 40 ms
 * whether or not anyone speaks.
 */
class CallAudio(
    ctx: Context,
    private val send: (ByteArray) -> Unit,
) {
    @Volatile private var running = false
    private val frames = LinkedBlockingQueue<ByteArray>(20)
    private val incoming = LinkedBlockingQueue<ByteArray>(50)
    private val threads = ArrayList<Thread>()
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var oldMode = AudioManager.MODE_NORMAL

    fun start() {
        running = true
        oldMode = am.mode
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        threads += Thread({ guard { captureLoop() } }, "call-capture")
        threads += Thread({ guard { sendLoop() } }, "call-send")
        threads += Thread({ guard { playLoop() } }, "call-play")
        threads.forEach { it.start() }
    }

    fun stop() {
        running = false
        threads.forEach { it.interrupt() }
        threads.clear()
        @Suppress("DEPRECATION")
        am.isSpeakerphoneOn = false
        am.mode = oldMode
    }

    @Suppress("DEPRECATION")
    fun speaker(on: Boolean) {
        am.isSpeakerphoneOn = on
    }

    fun play(payload: ByteArray) {
        var at = 0
        while (at < payload.size) {
            val n = payload[at].toInt() and 0xff
            if (n == 0 || at + 1 + n > payload.size) break
            incoming.offer(payload.copyOfRange(at + 1, at + 1 + n))
            at += 1 + n
        }
    }

    private fun guard(f: () -> Unit) {
        try {
            f()
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            android.util.Log.e("pnpc", "call audio", e)
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun captureLoop() {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, FRAME_BYTES * 4))
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_BYTES)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        rec.startRecording()
        val pcm = ByteArray(FRAME_BYTES)
        val info = MediaCodec.BufferInfo()
        var pts = 0L
        try {
            while (running) {
                var got = 0
                while (got < pcm.size && running) {
                    val n = rec.read(pcm, got, pcm.size - got)
                    if (n < 0) throw IllegalStateException("microphone error $n")
                    got += n
                }
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val b = enc.getInputBuffer(inIdx)!!
                    b.clear()
                    b.put(pcm)
                    enc.queueInputBuffer(inIdx, 0, pcm.size, pts, 0)
                    pts += 20_000
                }
                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(info, 0)
                    if (outIdx < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size in 1..MAX_FRAME) {
                        val b = enc.getOutputBuffer(outIdx)!!
                        val f = ByteArray(info.size)
                        b.position(info.offset)
                        b.get(f)
                        if (!frames.offer(f)) frames.poll()
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                }
            }
        } finally {
            rec.stop()
            rec.release()
            enc.stop()
            enc.release()
        }
    }

    /** Exactly one payload every 40 ms. */
    private fun sendLoop() {
        var next = System.nanoTime()
        while (running) {
            val p = ByteArray(160)
            var at = 0
            for (i in 0 until 2) {
                val f = frames.peek() ?: break
                if (at + 1 + f.size > 160) break
                frames.poll()
                p[at] = f.size.toByte()
                f.copyInto(p, at + 1)
                at += 1 + f.size
            }
            send(p)
            next += 40_000_000L
            val wait = next - System.nanoTime()
            when {
                wait > 0 -> Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                // After a short stall, catch up so the number of packets stays the same; after a long one, restart.
                wait < -400_000_000L -> next = System.nanoTime()
            }
        }
    }

    private fun playLoop() {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1).apply {
            val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            head.put("OpusHead".toByteArray()).put(1).put(1).putShort(312).putInt(RATE).putShort(0).put(0)
            head.flip()
            setByteBuffer("csd-0", head)
            setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(6_500_000L).apply { flip() })
            setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000L).apply { flip() })
        }
        val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        dec.configure(fmt, null, null, 0)
        dec.start()
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(FRAME_BYTES * 10)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        val info = MediaCodec.BufferInfo()
        var pts = 0L
        val out = ByteArray(FRAME_BYTES * 6)
        try {
            while (running) {
                val f = incoming.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val inIdx = dec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val b = dec.getInputBuffer(inIdx)!!
                    b.clear()
                    b.put(f)
                    dec.queueInputBuffer(inIdx, 0, f.size, pts, 0)
                    pts += 20_000
                }
                while (true) {
                    val outIdx = dec.dequeueOutputBuffer(info, 0)
                    if (outIdx < 0) break
                    if (info.size > 0) {
                        val n = minOf(info.size, out.size)
                        val b = dec.getOutputBuffer(outIdx)!!
                        b.position(info.offset)
                        b.get(out, 0, n)
                        track.write(out, 0, n)
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                }
            }
        } finally {
            track.stop()
            track.release()
            dec.stop()
            dec.release()
        }
    }

    companion object {
        const val RATE = 48_000
        const val BITRATE = 30_000
        /** 20 ms of 16-bit mono audio. */
        const val FRAME_BYTES = RATE / 50 * 2
        /** Two frames and their length bytes fit in 160 bytes. */
        const val MAX_FRAME = 79
    }
}
