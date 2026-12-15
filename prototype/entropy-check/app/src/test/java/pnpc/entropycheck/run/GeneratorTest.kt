package pnpc.entropycheck.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pnpc.entropycheck.camera.Frame
import pnpc.entropycheck.camera.FrameSource
import pnpc.entropycheck.core.EntropyModel
import pnpc.entropycheck.core.ToeplitzExtractor
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A simulated sensor behind a white sheet: Poisson shot noise (normal approximation), Gaussian read
 * noise and a fixed per-pixel offset. Light is in electrons per nanosecond of exposure; [light] can
 * change during the run. Sets [stop] after [frameCount] frames, as the user's Stop button would.
 */
private class SimulatedCamera(
    val gain: Double,
    val readSigma: Double,
    val stop: AtomicBoolean,
    val frameCount: Int,
    samplesPerFrame: Int = 8192,
    val light: (frame: Int) -> Double,
    val smooth: Boolean = false,
) : FrameSource {
    private val rnd = Random(11)
    private val offsets = IntArray(samplesPerFrame) { BLACK + rnd.nextInt(20) - 10 }
    private var exposure = 0L
    private var iso = 0
    var produced = 0

    override val exposureRangeNs = 1_000L to 1_000_000_000L
    override val error: String? = null
    override fun droppedFrames() = 0L

    override fun setSettings(exposureNs: Long, iso: Int, torch: Boolean) {
        exposure = exposureNs
        this.iso = iso
    }

    override fun matchesRequest(f: Frame) = f.exposureNs == exposure && f.iso == iso

    override fun nextFrame(timeoutMs: Long): Frame? {
        if (produced >= frameCount) {
            stop.set(true)
            return null
        }
        val electrons = exposure * light(produced)
        produced++
        val raw = IntArray(offsets.size) {
            val e = electrons + sqrt(electrons) * rnd.nextGaussian()
            (offsets[it] + e * gain + readSigma * rnd.nextGaussian()).roundToInt().coerceIn(0, WHITE)
        }
        val samples = if (!smooth) raw else IntArray(raw.size) { (raw[it] + raw[minOf(it + 1, raw.size - 1)]) / 2 }
        return Frame(samples, produced * 33_000_000L, exposure, iso, BLACK.toDouble(), WHITE, 3)
    }

    companion object {
        const val BLACK = 64
        const val WHITE = 4000
    }
}

class GeneratorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val gain = 0.5
    private val readSigma = 1.5
    private val exposureNs = 2_000_000L

    /** Light that fills the pixels to half their range at the calibrated exposure. */
    private val halfLight = (SimulatedCamera.WHITE - SimulatedCamera.BLACK) * 0.5 / gain / exposureNs

    /** What a passing calibration of the simulated sensor would hand over. */
    private fun calibration(): Calibration {
        val mean = (SimulatedCamera.WHITE - SimulatedCamera.BLACK) * 0.5
        val window = EntropyModel.window(gain, mean)
        val credit = 0.5 * window.bits
        val out = ToeplitzExtractor.outputBitsFor(Calibrator.BLOCK_BITS * credit / window.bits)
        return Calibration(true, emptyList(), 100, exposureNs, gain, readSigma * readSigma + 1.0 / 12, window, credit, out, 30.0, 0.0)
    }

    private fun run(cam: SimulatedCamera, stop: AtomicBoolean, target: Double? = null): Pair<GenStats, RunFiles> {
        val files = RunFiles(tmp.newFolder())
        files.writeText("report.txt", "calibration\n")
        val st = Generator(
            cam, calibration(), files, target, stop, log = {}, onStats = {},
            status = { DeviceStatus(30.0, 80, true, 0) }, logEveryNs = 0,
        ).run()
        return st to files
    }

    @Test
    fun cleanShotNoiseIsUsedAndExtracted() {
        val stop = AtomicBoolean(false)
        val cal = calibration()
        assertEquals(4, cal.window.bits) // shot noise sigma 31 DN
        val cam = SimulatedCamera(gain, readSigma, stop, frameCount = 40, light = { halfLight })
        val (st, files) = run(cam, stop)

        assertEquals(40, st.frames)
        assertEquals(39, st.usedFrames) // the first frame only serves as the pair for the second
        assertEquals(0, st.physicsFails)
        assertEquals(0, st.healthFails)
        // 8192 samples x 4 bits = 8 blocks per frame; each block is either extracted or dropped.
        val blocks = st.extractedBits / cal.outputBits
        assertEquals(0, st.extractedBits % cal.outputBits)
        assertEquals(st.usedFrames * 8, blocks + st.droppedForCpu)
        assertTrue(blocks > 0)

        val out = files.file("extracted-TEST-ONLY.bin").readBytes()
        assertEquals(st.extractedBits / 8, out.size.toLong())
        // Byte frequencies of the extractor output: chi-square with 255 degrees of freedom.
        val counts = IntArray(256)
        for (b in out) counts[b.toInt() and 0xFF]++
        val e = out.size / 256.0
        val chi = counts.sumOf { (it - e) * (it - e) / e }
        assertTrue("chi2 = $chi over ${out.size} bytes", chi < 350)

        val soak = files.file("soak.csv").readLines()
        assertTrue(soak.size > 2)
        val columns = soak[0].split(",").size
        for (row in soak.drop(1)) assertEquals(row, columns, row.split(",").size)
        assertTrue(files.file("report.txt").readText().contains("Overnight run summary"))
    }

    @Test
    fun processedFramesAreRejected() {
        val stop = AtomicBoolean(false)
        val cam = SimulatedCamera(gain, readSigma, stop, frameCount = 20, light = { halfLight }, smooth = true)
        val (st, _) = run(cam, stop)
        assertEquals(0, st.usedFrames)
        assertEquals(19, st.physicsFails)
        assertEquals(0, st.extractedBits)
    }

    @Test
    fun followsTheTorchWhenItDims() {
        val stop = AtomicBoolean(false)
        // The light drops to 30 % after frame 15, as if the torch were throttled.
        val cam = SimulatedCamera(gain, readSigma, stop, frameCount = 40, light = { f -> if (f < 15) halfLight else 0.3 * halfLight })
        val (st, _) = run(cam, stop)
        assertTrue(st.lightAdjusts >= 1)
        assertTrue("used ${st.usedFrames}", st.usedFrames >= 35) // generation carries on at the longer exposure
        assertEquals(0, st.physicsFails)
        assertTrue(st.meanFraction in 0.35..0.7)
    }

    @Test
    fun darknessPausesGeneration() {
        val stop = AtomicBoolean(false)
        // Torch off after frame 10: even the longest exposure can't reach the working range.
        val cam = SimulatedCamera(gain, readSigma, stop, frameCount = 30, light = { f -> if (f < 10) halfLight else 0.0 })
        val (st, _) = run(cam, stop)
        assertEquals(9, st.usedFrames)
        assertTrue(st.lightAdjusts >= 20)
    }

    @Test
    fun targetRateSkipsFrames() {
        val stop = AtomicBoolean(false)
        val cam = SimulatedCamera(gain, readSigma, stop, frameCount = 30, light = { halfLight })
        val (st, _) = run(cam, stop, target = 0.001)
        assertTrue(st.skippedForRate > 0)
        assertTrue(st.usedFrames >= 1)
    }
}
