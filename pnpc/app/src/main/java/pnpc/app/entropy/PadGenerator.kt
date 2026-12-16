package pnpc.app.entropy

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import pnpc.app.camera.Frame
import pnpc.app.camera.FrameSource
import pnpc.core.Contribution
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/** The files of one calibration, kept for diagnosis. */
class RunFiles(val dir: File) {
    init {
        dir.mkdirs()
    }

    val id: String get() = dir.name
    fun file(name: String) = File(dir, name)
    fun writeText(name: String, text: String) = file(name).writeText(text)

    companion object {
        fun create(context: Context): RunFiles {
            val base = File(context.filesDir, "calibration")
            base.listFiles()?.sortedBy { it.name }?.dropLast(4)?.forEach { it.deleteRecursively() }
            return RunFiles(File(base, SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())))
        }
    }
}

/** Battery and thermal state; generation pauses when the phone gets hot. */
data class DeviceStatus(val batteryTempC: Double, val batteryPercent: Int, val charging: Boolean, val thermal: Int) {
    val hot: Boolean get() = thermal >= PowerManager.THERMAL_STATUS_SEVERE || batteryTempC >= HOT_C

    /** Cool enough to go on after a pause; a few degrees below [hot], so it doesn't flip back at once. */
    val cool: Boolean get() = thermal < PowerManager.THERMAL_STATUS_SEVERE && batteryTempC < COOL_C

    /** What a pause tells the person: the battery's temperature now, and the one it goes on at. */
    fun pauseText(): String =
        if (batteryTempC >= COOL_C) {
            "Paused: the phone is hot. Battery %.0f °C, going on below %.0f °C.".format(batteryTempC, COOL_C)
        } else {
            "Paused: Android reports the phone is overheating (battery %.0f °C). Going on once it no longer does.".format(batteryTempC)
        }

    companion object {
        const val HOT_C = 45.0
        const val COOL_C = 42.0

        fun read(context: Context): DeviceStatus {
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
            val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            val thermal = context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: -1
            return DeviceStatus(temp, if (level >= 0 && scale > 0) level * 100 / scale else -1, plugged, thermal)
        }
    }
}

data class PadStats(
    val elapsedS: Double,
    val bytes: Long,
    val target: Long,
    val rateMbps: Double,
    val usedFrames: Long,
    val rejectedFrames: Long,
    val paused: String?,
)

/**
 * Pad generation (design §5): streams frames at the calibrated settings, checks every frame against
 * the photon transfer curve and the SP 800-90B health tests, and extracts with the fixed Toeplitz
 * seed into this phone's contribution until [targetBytes] are ready.
 */
class PadGenerator(
    private val s: FrameSource,
    private val cal: Calibration,
    private val contribution: Contribution,
    private val targetBytes: Long,
    private val stop: AtomicBoolean,
    private val status: () -> DeviceStatus,
    private val onStats: (PadStats) -> Unit,
) {
    private val blockBits = Calibrator.BLOCK_BITS
    private val m = cal.outputBits
    private val window = cal.window
    private val minE = max(s.exposureRangeNs.first, 1_000L)
    private val maxE = minOf(s.exposureRangeNs.second, Calibrator.MAX_EXPOSURE_NS)
    private val used = AtomicLong()
    private val rejected = AtomicLong()

    /** Bytes still to write, including the 32-byte check key if it is missing. */
    private fun needed(): Long = targetBytes - contribution.totalBytes() + (if (contribution.hasCheckKey()) 0 else 32)

    fun run(): PadStats {
        val extractor = ToeplitzExtractor(blockBits, m, Seed.words)
        val threads = Calibrator.threadCount()
        val pool = Executors.newFixedThreadPool(threads)
        val permits = Semaphore(threads * 3)
        val writer = contribution.Writer()
        val start = System.nanoTime()
        val startBytes = contribution.totalBytes()
        val left = AtomicLong(needed())
        val bits = BitSink(writer, left)
        val packer = BitPacker(blockBits) { block ->
            if (!permits.tryAcquire()) return@BitPacker
            pool.execute {
                try {
                    val out = LongArray(extractor.outputWords)
                    extractor.extract(block, out)
                    bits.write(out, m)
                } finally {
                    permits.release()
                }
            }
        }
        val rct = RepetitionCountTest(cal.credit)
        val apt = AdaptiveProportionTest(cal.credit)
        var exposure = cal.exposureNs
        s.setSettings(exposure, cal.iso)
        var prev: Frame? = null
        var lastStats = 0L
        var paused: String? = null
        var lastStatus = 0L
        var device = status()

        fun stats(): PadStats {
            val el = (System.nanoTime() - start) / 1e9
            val made = contribution.totalBytes() - startBytes
            return PadStats(el, contribution.totalBytes(), targetBytes, if (el > 0) made * 8 / el / 1e6 else 0.0, used.get(), rejected.get(), paused)
        }

        try {
            while (!stop.get() && left.get() > 0) {
                val now = System.nanoTime()
                if (now - lastStats > 1_000_000_000L) {
                    lastStats = now
                    onStats(stats())
                }
                if (now - lastStatus > 10_000_000_000L) {
                    lastStatus = now
                    device = status()
                }
                if (device.hot) {
                    // Too hot: turn the camera and torch off, and go on once the phone has cooled.
                    paused = device.pauseText()
                    onStats(stats())
                    prev = null
                    packer.discardPartial()
                    s.pause()
                    val cooled = coolDown {
                        device = it
                        paused = it.pauseText()
                        onStats(stats())
                    }
                    if (!cooled) break
                    s.resume()
                    lastStatus = System.nanoTime()
                    paused = "Cooled down. Going on…"
                    onStats(stats())
                    continue
                }
                val f = s.nextFrame(1_000) // short, so a stop is noticed quickly
                if (f == null) {
                    val err = s.error ?: continue
                    // A hot phone may take the camera away. Then cool down and reopen it, as above.
                    device = status()
                    lastStatus = System.nanoTime()
                    if (device.hot) continue
                    throw IllegalStateException(err)
                }
                if (!s.matchesRequest(f)) {
                    prev = null
                    continue
                }
                val meanFrac = (Stats.mean(f.samples) - f.black) / (f.white - f.black)
                if (meanFrac < 0.35 || meanFrac > 0.7) {
                    val next = (exposure * 0.5 / max(meanFrac, 0.01)).toLong().coerceIn(minE, maxE)
                    if (next != exposure) {
                        exposure = next
                        s.setSettings(exposure, cal.iso)
                    }
                    paused = if (meanFrac < 0.05) "Paused: too dark. Is the torch on and the phone on white paper?" else "Adjusting to the light…"
                    prev = null
                    packer.discardPartial()
                    continue
                }
                val p = prev
                prev = f
                if (p == null) continue
                val ps = Stats.pair(p.samples, f.samples)
                val signal = ps.mean - f.black
                val expected = cal.gain * signal + max(0.0, cal.readVariance)
                val ratio = ps.variance / expected
                if (ratio < 0.75 || ratio > 1.33 || !EntropyModel.windowHolds(window, cal.gain, signal)) {
                    rejected.incrementAndGet()
                    paused = "Checking the light…"
                    packer.discardPartial()
                    continue
                }
                var failed = false
                for (v in f.samples) {
                    val x = window.sample(v)
                    if (rct.feed(x) or apt.feed(x)) failed = true
                }
                if (failed) {
                    rejected.incrementAndGet()
                    packer.discardPartial()
                    continue
                }
                paused = null
                for (v in f.samples) packer.add(window.sample(v), window.bits)
                used.incrementAndGet()
            }
        } finally {
            pool.shutdown()
            pool.awaitTermination(10, TimeUnit.SECONDS)
            writer.close()
        }
        return stats().also(onStats)
    }

    /**
     * Waits, checking [stop] every second and the temperature every 10 seconds, until the phone
     * is [DeviceStatus.cool]. Returns false if stopped first.
     */
    private fun coolDown(seen: (DeviceStatus) -> Unit): Boolean {
        var waited = 0
        while (!stop.get()) {
            Thread.sleep(1000)
            if (++waited % 10 != 0) continue
            val d = status()
            seen(d)
            if (d.cool) return true
        }
        return false
    }

    /** Packs extracted bits into bytes for the contribution, stopping when enough are written. */
    private class BitSink(private val w: Contribution.Writer, private val left: AtomicLong) {
        private var acc = 0
        private var accBits = 0
        private val buf = ByteArray(4096)
        private var n = 0

        @Synchronized
        fun write(words: LongArray, bits: Int) {
            for (i in 0 until bits) {
                if (left.get() <= 0) break
                acc = acc or (((words[i ushr 6] ushr (i and 63)) and 1L).toInt() shl accBits)
                if (++accBits == 8) {
                    buf[n++] = acc.toByte()
                    acc = 0
                    accBits = 0
                    if (n == buf.size || left.get() - n <= 0) flush()
                }
            }
        }

        private fun flush() {
            val take = minOf(n.toLong(), left.get()).toInt()
            if (take > 0) w.write(buf, 0, take)
            left.addAndGet(-take.toLong())
            n = 0
        }
    }
}
