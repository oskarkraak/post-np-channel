package pnpc.entropycheck

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import pnpc.entropycheck.camera.CameraProbe
import pnpc.entropycheck.camera.RawSession
import pnpc.entropycheck.core.Roi
import pnpc.entropycheck.run.Calibrator
import pnpc.entropycheck.run.DeviceStatus
import pnpc.entropycheck.run.GenStats
import pnpc.entropycheck.run.Generator
import pnpc.entropycheck.run.RunFiles
import pnpc.entropycheck.run.Stopped
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val stop = AtomicBoolean(false)

    @Volatile
    private var busy = false

    private val targets = listOf<Double?>(3.0, 1.0, 10.0, null)
    private var targetIndex = 0

    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var buttons: List<Button>
    private lateinit var targetButton: Button
    private lateinit var stopButton: Button

    private val cameraManager by lazy { getSystemService(CAMERA_SERVICE) as CameraManager }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
        setStatus("Ready. Start with Check camera.")
        log("PNPC Entropy Check 0.1. Measures camera noise; its output files are test data, never pads.")
    }

    private fun buildUi(): View {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.BLACK)
        }
        root.addView(TextView(this).apply {
            text = "PNPC Entropy Check"
            textSize = 22f
            setTextColor(Color.WHITE)
        })
        status = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.rgb(220, 220, 220))
            setPadding(0, pad / 2, 0, pad / 2)
        }
        root.addView(status)

        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        }
        val check = button("Check camera") { checkCamera() }
        val calibrate = button("Calibrate") { start(runAfter = false) }
        val overnight = button("Overnight run") { start(runAfter = true) }
        targetButton = button(targetLabel()) {
            targetIndex = (targetIndex + 1) % targets.size
            targetButton.text = targetLabel()
        }
        stopButton = button("Stop") {
            stop.set(true)
            setStatus("Stopping…")
        }
        val export = button("Export") { export() }
        buttons = listOf(check, calibrate, overnight, targetButton, export)

        fun row(vararg views: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            views.forEach { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
        }
        root.addView(row(check, calibrate, export))
        root.addView(row(overnight, targetButton, stopButton))

        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Color.rgb(170, 170, 170))
            setTextIsSelectable(true)
        }
        scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        updateButtons()
        return root
    }

    private fun targetLabel() = "Target: " + (targets[targetIndex]?.let { "%.0f Mbit/s".format(it) } ?: "max")

    private fun setStatus(text: String) = main.post { status.text = text }

    private fun log(line: String) = main.post {
        logView.append(line + "\n")
        if (logView.text.length > 60_000) logView.text = logView.text.subSequence(logView.text.length - 40_000, logView.text.length)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun updateButtons() = main.post {
        buttons.forEach { it.isEnabled = !busy }
        stopButton.isEnabled = busy
    }

    private fun dim(on: Boolean) = main.post {
        val lp = window.attributes
        lp.screenBrightness = if (on) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun hasCamera(): Boolean {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) return true
        setStatus("Camera access is needed. Allow it and try again.")
        requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        return false
    }

    private fun checkCamera() {
        if (!hasCamera()) return
        try {
            val all = CameraProbe.all(cameraManager)
            all.forEach { log(it.describe()) }
            val best = CameraProbe.best(cameraManager)
            if (best == null) {
                setStatus("No usable camera: this phone can't run the test. See the log for why.")
            } else {
                setStatus("Camera ${best.id} looks usable. Next: Calibrate.")
            }
        } catch (e: Exception) {
            setStatus("Camera check failed: ${e.message}")
        }
    }

    private fun start(runAfter: Boolean) {
        if (busy || !hasCamera()) return
        val info = CameraProbe.best(cameraManager)
        if (info == null) {
            setStatus("No usable camera. Tap Check camera to see why.")
            return
        }
        busy = true
        stop.set(false)
        updateButtons()
        val target = targets[targetIndex]
        worker.execute {
            var session: RawSession? = null
            try {
                for (i in 10 downTo 1) {
                    if (stop.get()) throw Stopped()
                    setStatus("Lay the phone on its back, screen up, on a sheet of white paper. Starting in $i s…")
                    Thread.sleep(1000)
                }
                setStatus("Measuring with the torch on. Keep the phone still…")
                dim(true)
                val raw = info.rawSize!!
                val files = RunFiles.create(this)
                session = RawSession(cameraManager, info, Roi.centralSquare(raw.width, raw.height, 1024))
                session.open()
                val cal = Calibrator(session, files, stop) { log(it) }.run()
                if (!cal.pass) {
                    setStatus("FAIL. Reasons are at the end of the log. Export saves the report.")
                    return@execute
                }
                if (!runAfter) {
                    setStatus("PASS. Export saves the report and samples.")
                    return@execute
                }
                setStatus("Calibration passed. Generating test output; tap Stop in the morning.")
                Generator(session, cal, files, target, stop, { log(it) }, { showStats(it) }, { DeviceStatus.read(this) }).run()
                setStatus("Run stopped. Export saves the results.")
            } catch (e: Stopped) {
                setStatus("Stopped.")
            } catch (e: Exception) {
                log("Error: ${e.message}")
                setStatus("Error: ${e.message}")
            } finally {
                session?.close()
                dim(false)
                busy = false
                updateButtons()
            }
        }
    }

    private fun showStats(st: GenStats) {
        setStatus(
            ("Running %s. Output %.1f Mbit (%.2f Mbit/s)\n" +
                "Frames %d, used %d, physics fails %d, health fails %d\n" +
                "Brightness %.0f %%, noise ratio %.3f\n" +
                "Battery %.1f °C, %d %%%s, thermal %s").format(
                Calibrator.duration(st.elapsedS), st.extractedMbit, st.rateMbps,
                st.frames, st.usedFrames, st.physicsFails, st.healthFails,
                st.meanFraction * 100, st.noiseRatio,
                st.status.batteryTempC, st.status.batteryPercent, if (st.status.charging) ", charging" else "", st.status.thermalName,
            ),
        )
    }

    private fun export() {
        if (busy) return
        val dir = RunFiles.latest(this)
        if (dir == null) {
            setStatus("Nothing to export yet.")
            return
        }
        worker.execute {
            try {
                val where = RunFiles.export(this, dir)
                setStatus("Exported to $where")
                log("Exported ${dir.listFiles()?.size ?: 0} files to $where")
            } catch (e: Exception) {
                setStatus("Export failed: ${e.message}")
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (busy) {
            stop.set(true)
            log("The app left the screen, so the run stopped (Android cuts camera access in the background).")
        }
    }

    override fun onDestroy() {
        stop.set(true)
        worker.shutdown()
        super.onDestroy()
    }
}
