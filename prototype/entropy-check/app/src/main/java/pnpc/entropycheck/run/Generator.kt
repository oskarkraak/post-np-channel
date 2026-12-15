package pnpc.entropycheck.run

import pnpc.entropycheck.camera.Frame
import pnpc.entropycheck.camera.FrameSource
import pnpc.entropycheck.core.AdaptiveProportionTest
import pnpc.entropycheck.core.BitPacker
import pnpc.entropycheck.core.BitWriter
import pnpc.entropycheck.core.EntropyModel
import pnpc.entropycheck.core.RepetitionCountTest
import pnpc.entropycheck.core.Stats
import pnpc.entropycheck.core.ToeplitzExtractor
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/** Live numbers for the screen. */
data class GenStats(
    val elapsedS: Double,
    val frames: Long,
    val usedFrames: Long,
    val physicsFails: Long,
    val lightAdjusts: Long,
    val healthFails: Long,
    val skippedForRate: Long,
    val droppedForCpu: Long,
    val extractedBits: Long,
    val extractedMbit: Double,
    val rateMbps: Double,
    val meanFraction: Double,
    val noiseRatio: Double,
    val status: DeviceStatus,
)

/**
 * The overnight run: streams frames at the calibrated settings, checks each frame, and feeds the
 * sample bits of frames that pass to the extractor. Output is test data only.
 */
class Generator(
    private val s: FrameSource,
    private val cal: Calibration,
    private val files: RunFiles,
    /** Output rate to aim for, in Mbit/s; null for as fast as possible. */
    private val targetMbps: Double?,
    private val stop: AtomicBoolean,
    private val log: (String) -> Unit,
    private val onStats: (GenStats) -> Unit,
    private val status: () -> DeviceStatus,
    /** How often a row goes into soak.csv. */
    private val logEveryNs: Long = 60_000_000_000L,
) {
    private val blockBits = Calibrator.BLOCK_BITS
    private val m = cal.outputBits
    private val window = cal.window
    private val minE = max(s.exposureRangeNs.first, 1_000L)
    private val maxE = minOf(s.exposureRangeNs.second, Calibrator.MAX_EXPOSURE_NS)

    private val frames = AtomicLong()
    private val used = AtomicLong()
    private val physicsFails = AtomicLong()
    private val lightAdjusts = AtomicLong()
    private val healthFails = AtomicLong()
    private val skipped = AtomicLong()
    private val droppedBlocks = AtomicLong()
    private val submittedBits = AtomicLong()
    private val extractedBits = AtomicLong()

    /** Runs until [stop] is set or the camera fails, and returns the final numbers. */
    fun run(): GenStats {
        val rnd = SecureRandom()
        val seed = LongArray(ToeplitzExtractor.seedWords(blockBits, m)) { rnd.nextLong() }
        val extractor = ToeplitzExtractor(blockBits, m, seed)
        val threads = Calibrator.threadCount()
        val pool = Executors.newFixedThreadPool(threads)
        val permits = Semaphore(threads * 3)
        val writer = BitWriter(files.stream("extracted-TEST-ONLY.bin"), OUTPUT_CAP_BYTES)
        val packer = BitPacker(blockBits) { block ->
            if (!permits.tryAcquire()) {
                droppedBlocks.incrementAndGet()
                return@BitPacker
            }
            submittedBits.addAndGet(m.toLong())
            pool.execute {
                try {
                    val out = LongArray(extractor.outputWords)
                    extractor.extract(block, out)
                    writer.write(out, m)
                    extractedBits.addAndGet(m.toLong())
                } finally {
                    permits.release()
                }
            }
        }
        val rct = RepetitionCountTest(cal.credit)
        val apt = AdaptiveProportionTest(cal.credit)

        val soakHeader = "time,elapsed_s,frames,used_frames,physics_fails,light_adjusts,health_fails,skipped_for_rate,dropped_blocks," +
            "extracted_mbit,rate_mbps,mean_fraction,noise_ratio,exposure_ms,battery_temp_c,battery_percent,charging,thermal\n"
        files.writeText("soak.csv", soakHeader)
        log(
            "Overnight run: target %s, %d bits per sample, %.2f credited, %d output bits per block, %d threads"
                .format(targetMbps?.let { "%.0f Mbit/s".format(it) } ?: "as fast as possible", window.bits, cal.credit, m, threads),
        )

        var final: GenStats? = null
        var exposure = cal.exposureNs
        s.setSettings(exposure, cal.iso)
        var prev: Frame? = null
        val start = System.nanoTime()
        var lastStats = start
        var lastLog = start
        var lastLogBits = 0L
        var meanFrac = 0.0
        var ratio = 0.0
        val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

        try {
            while (!stop.get()) {
                val now = System.nanoTime()
                if (now - lastStats > 1_000_000_000L) {
                    lastStats = now
                    onStats(stats(now - start, meanFrac, ratio))
                }
                if (now - lastLog > logEveryNs) {
                    val st = stats(now - start, meanFrac, ratio)
                    val rate = (extractedBits.get() - lastLogBits) / ((now - lastLog) / 1e9) / 1e6
                    lastLogBits = extractedBits.get()
                    lastLog = now
                    files.appendText(
                        "soak.csv",
                        "%s,%.0f,%d,%d,%d,%d,%d,%d,%d,%.1f,%.3f,%.3f,%.3f,%.3f,%.1f,%d,%b,%s\n".format(
                            Locale.US,
                            clock.format(Date()), st.elapsedS, st.frames, st.usedFrames, st.physicsFails, st.lightAdjusts, st.healthFails,
                            st.skippedForRate, st.droppedForCpu, st.extractedMbit, rate, meanFrac, ratio, exposure / 1e6,
                            st.status.batteryTempC, st.status.batteryPercent, st.status.charging, st.status.thermalName,
                        ),
                    )
                }

                val f = s.nextFrame(20_000)
                if (f == null) {
                    s.error?.let { throw IllegalStateException(it) }
                    continue
                }
                frames.incrementAndGet()
                if (!s.matchesRequest(f)) {
                    prev = null
                    continue
                }
                meanFrac = (Stats.mean(f.samples) - f.black) / (f.white - f.black)

                // Follow slow brightness drift, e.g. a warming torch.
                if (meanFrac < 0.35 || meanFrac > 0.7) {
                    val next = (exposure * 0.5 / max(meanFrac, 0.01)).toLong().coerceIn(minE, maxE)
                    if (next != exposure) {
                        exposure = next
                        s.setSettings(exposure, cal.iso)
                        log("Brightness at %.0f %%: exposure now %.3f ms".format(meanFrac * 100, exposure / 1e6))
                    }
                    lightAdjusts.incrementAndGet()
                    prev = null
                    packer.discardPartial()
                    continue
                }

                val p = prev
                prev = f
                if (p == null) continue

                // Physics check: frame-to-frame noise must match the calibrated photon transfer curve.
                val ps = Stats.pair(p.samples, f.samples)
                val signal = ps.mean - f.black
                val expected = cal.gain * signal + max(0.0, cal.readVariance)
                ratio = ps.variance / expected
                if (ratio < 0.75 || ratio > 1.33 || !EntropyModel.windowHolds(window, cal.gain, signal)) {
                    physicsFails.incrementAndGet()
                    packer.discardPartial()
                    continue
                }

                // SP 800-90B health tests on every sample of the frame.
                var failed = false
                for (v in f.samples) {
                    val x = window.sample(v)
                    val r = rct.feed(x)
                    val a = apt.feed(x)
                    if (r || a) failed = true
                }
                if (failed) {
                    healthFails.incrementAndGet()
                    packer.discardPartial()
                    continue
                }

                if (targetMbps != null) {
                    val elapsed = (System.nanoTime() - start) / 1e9
                    if (submittedBits.get() > targetMbps * 1e6 * elapsed) {
                        skipped.incrementAndGet()
                        continue
                    }
                }
                for (v in f.samples) packer.add(window.sample(v), window.bits)
                used.incrementAndGet()
            }
        } finally {
            pool.shutdown()
            pool.awaitTermination(10, TimeUnit.SECONDS)
            writer.close()
            val st = stats(System.nanoTime() - start, meanFrac, ratio)
            val summary = buildString {
                appendLine()
                appendLine("Overnight run summary")
                appendLine("  duration: ${Calibrator.duration(st.elapsedS)}")
                appendLine("  frames: ${st.frames}, used: ${st.usedFrames}, physics-check fails: ${st.physicsFails}, brightness adjustments: ${st.lightAdjusts}, health-test fails: ${st.healthFails}")
                appendLine("  skipped to hold the target rate: ${st.skippedForRate}, blocks dropped because the CPU was busy: ${st.droppedForCpu}")
                appendLine("  extracted: %.1f Mbit, average %.2f Mbit/s".format(st.extractedMbit, st.extractedMbit / max(st.elapsedS, 1.0)))
                appendLine("  test output kept: ${writer.bytesWritten} bytes in extracted-TEST-ONLY.bin")
                appendLine("  camera frames dropped: ${s.droppedFrames()}")
                appendLine("  end state: battery %.1f °C, %d %%, thermal %s".format(st.status.batteryTempC, st.status.batteryPercent, st.status.thermalName))
            }
            files.appendText("report.txt", summary)
            log(summary)
            final = st
        }
        return final!!
    }

    private fun stats(elapsedNs: Long, meanFrac: Double, ratio: Double): GenStats {
        val elapsed = elapsedNs / 1e9
        return GenStats(
            elapsedS = elapsed,
            frames = frames.get(),
            usedFrames = used.get(),
            physicsFails = physicsFails.get(),
            lightAdjusts = lightAdjusts.get(),
            healthFails = healthFails.get(),
            skippedForRate = skipped.get(),
            droppedForCpu = droppedBlocks.get(),
            extractedBits = extractedBits.get(),
            extractedMbit = extractedBits.get() / 1e6,
            rateMbps = if (elapsed > 0) extractedBits.get() / elapsed / 1e6 else 0.0,
            meanFraction = meanFrac,
            noiseRatio = ratio,
            status = status(),
        )
    }

    companion object {
        const val OUTPUT_CAP_BYTES = 64L * 1024 * 1024
    }
}
