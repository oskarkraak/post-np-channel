package pnpc.app.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.StatFs
import android.view.WindowManager
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import pnpc.app.App
import pnpc.app.Messenger
import pnpc.app.camera.CameraProbe
import pnpc.app.camera.RawSession
import pnpc.app.entropy.Calibrator
import pnpc.app.entropy.DeviceStatus
import pnpc.app.entropy.PadGenerator
import pnpc.app.entropy.Roi
import pnpc.app.entropy.RunFiles
import pnpc.app.entropy.Stopped
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Prepare pad (journey §5.2): the phone lies on its back on white paper with the torch on, ideally
 * while charging overnight, and turns camera noise into this phone's contribution to the next pad.
 */
class PrepareActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val stop = AtomicBoolean(false)
    @Volatile private var busy = false
    private lateinit var status: TextView
    private lateinit var have: TextView
    private lateinit var sizes: RadioGroup
    private lateinit var start: Button
    private lateinit var stopButton: Button
    private val store get() = App.store

    private val presets = listOf(
        "Text only: 100 MB (about 11 years of texting)" to (100L shl 20),
        "Everyday: 8 GB (about 2 years of heavy use)" to (8L shl 30),
        "Long haul: 32 GB (about 8 years of heavy use)" to (32L shl 30),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Prepare pad"
        val root = Ui.column(this)
        have = Ui.text(this, "", 16f, bold = true)
        root.addView(have)
        root.addView(Ui.text(this, "How much pad to have ready for your next meeting:", 15f))
        sizes = RadioGroup(this)
        presets.forEachIndexed { i, (label, bytes) ->
            sizes.addView(RadioButton(this).apply {
                id = 100 + i
                text = label
                isChecked = bytes == store.targetBytes
            })
        }
        if (sizes.checkedRadioButtonId == -1) (sizes.getChildAt(1) as RadioButton).isChecked = true
        root.addView(sizes)
        root.addView(Ui.text(
            this,
            "First lay the phone on its back, screen up, on a sheet of white paper, plugged in to charge. Then tap Start where it lies. " +
                "The torch lights the paper; the app checks that the camera noise behaves like real photon noise and turns it into random data. " +
                "Keep the room dim or put something over the phone: light leaking in makes the check fail. " +
                "Larger pads mean fewer meetings, but a lost phone exposes more future messages.",
            14f, dim = true,
        ))
        start = Ui.button(this, "Start") { startRun() }
        stopButton = Ui.button(this, "Stop") { stopRun() }.apply { isEnabled = false }
        root.addView(Ui.row(this, Ui.weight(start), Ui.weight(stopButton)))
        status = Ui.text(this, "", 15f)
        root.addView(status)
        root.addView(Ui.button(this, "Delete the prepared pad") {
            val running = if (busy) " Preparing stops first." else ""
            Ui.confirm(this, "Delete prepared pad?", "The prepared random data is overwritten. Contacts are not affected.$running", "Delete") {
                // The worker runs one task at a time, so the wipe follows the end of any run.
                stopRun()
                worker.execute {
                    store.contribution.wipeAll()
                    setStatus("The prepared pad was deleted.")
                    Ui.main.post { refresh() }
                }
            }
        })
        if (pnpc.app.DebugHooks.ENABLED) {
            root.addView(Ui.button(this, "Debug: add 64 MB of test pad (not camera noise)") {
                worker.execute {
                    pnpc.app.DebugHooks.fillTestPad(store.contribution, 64L shl 20)
                    Ui.main.post { refresh() }
                }
            })
        }
        setContentView(Ui.scroll(this, root))
        refresh()
    }

    private fun target(): Long = presets[(sizes.checkedRadioButtonId - 100).coerceIn(0, presets.size - 1)].second

    private fun refresh() {
        val c = store.contribution
        val free = StatFs(filesDir.path).availableBytes
        have.text = "Ready: ${Messenger.padText(c.readyBytes())} · free space: ${Messenger.padText(free)}"
    }

    private fun setStatus(s: String) = Ui.main.post { status.text = s }

    /** Asks a run to stop; it notices within about a second, also while paused. */
    private fun stopRun() {
        if (!busy) return
        stop.set(true)
        stopButton.isEnabled = false
        setStatus("Stopping…")
    }

    private fun dim(on: Boolean) = Ui.main.post {
        val lp = window.attributes
        lp.screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun startRun() {
        if (busy) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        val target = target()
        store.targetBytes = target
        val c = store.contribution
        if (c.totalBytes() >= target) {
            setStatus("Already prepared: ${Messenger.padText(c.readyBytes())}. Choose a larger size to add more.")
            return
        }
        val free = StatFs(filesDir.path).availableBytes
        if (target - c.totalBytes() > free - (512L shl 20)) {
            setStatus("Not enough free space: ${Messenger.padText(target - c.totalBytes())} needed, ${Messenger.padText(free)} free.")
            return
        }
        val cm = getSystemService(CameraManager::class.java)
        val info = CameraProbe.best(cm)
        if (info == null) {
            setStatus("This phone's camera can't deliver raw sensor data with manual exposure, so it can't make pad. Pairing needs pad prepared on both phones, so this phone can't add contacts.")
            return
        }
        busy = true
        stop.set(false)
        start.isEnabled = false
        stopButton.isEnabled = true
        worker.execute {
            var session: RawSession? = null
            try {
                setStatus("Checking the camera with the torch on. Keep the phone still…")
                dim(true)
                val raw = info.rawSize!!
                val files = RunFiles.create(this)
                session = RawSession(cm, info, Roi.centralSquare(raw.width, raw.height, 1024))
                session.open()
                val cal = Calibrator(session, files, stop) { }.run()
                if (!cal.pass) {
                    val light = cal.reasons.any { it.contains("straight line") || it.contains("correlated") }
                    setStatus(
                        "The check failed:\n" + cal.reasons.joinToString("\n") { "• $it" } +
                            if (light) "\n\nLight is probably getting in, or the phone moved: leave it lying still on the paper, cover it or dim the room, then try again." else "",
                    )
                    return@execute
                }
                setStatus("The check passed. Generating…")
                val result = PadGenerator(session, cal, store.contribution, target, stop, { DeviceStatus.read(this) }) { st ->
                    val left = (st.target - st.bytes).coerceAtLeast(0)
                    val eta = if (st.rateMbps > 0) Calibrator.duration(left * 8 / (st.rateMbps * 1e6)) else "…"
                    // After Stop, keep showing "Stopping…" until the run has ended.
                    if (!stop.get()) setStatus(
                        "${Messenger.padText(st.bytes)} of ${Messenger.padText(st.target)} · %.1f Mbit/s · %s left".format(st.rateMbps, eta) +
                            (st.paused?.let { "\n$it" } ?: ""),
                    )
                    Ui.main.post { refresh() }
                }.run()
                setStatus(if (result.bytes >= target) "Done: ${Messenger.padText(store.contribution.readyBytes())} ready for your next meeting." else "Stopped at ${Messenger.padText(result.bytes)}. Start again to continue.")
            } catch (e: Stopped) {
                setStatus("Stopped.")
            } catch (e: Exception) {
                setStatus("Error: ${e.message}")
            } finally {
                session?.close()
                dim(false)
                busy = false
                Ui.main.post {
                    start.isEnabled = true
                    stopButton.isEnabled = false
                    refresh()
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRun()
        else setStatus("PNPC needs the camera to make pad.")
    }

    override fun onStop() {
        // The camera can't run in the background; leaving the screen stops generation.
        if (busy) stop.set(true)
        super.onStop()
    }

    override fun onDestroy() {
        stop.set(true)
        worker.shutdown()
        super.onDestroy()
    }
}
