package pnpc.app.entropy

import android.os.Build
import pnpc.app.camera.Frame
import pnpc.app.camera.RawSession
import pnpc.app.entropy.EntropyModel
import pnpc.app.entropy.Estimators
import pnpc.app.entropy.Ptc
import pnpc.app.entropy.PtcPoint
import pnpc.app.entropy.SampleWindow
import pnpc.app.entropy.Stats
import pnpc.app.entropy.ToeplitzExtractor
import pnpc.app.entropy.AdaptiveProportionTest
import pnpc.app.entropy.RepetitionCountTest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class Stopped : Exception("stopped by the user")

/** Settings and results that the overnight run reuses. */
data class Calibration(
    val pass: Boolean,
    val reasons: List<String>,
    val iso: Int,
    val exposureNs: Long,
    val gain: Double,
    val readVariance: Double,
    val window: SampleWindow,
    val credit: Double,
    val outputBits: Int,
    val fps: Double,
    val extractorMbps: Double,
)

/** Light search, photon transfer curve, processing checks and entropy estimates (see README). */
class Calibrator(
    private val s: RawSession,
    private val files: RunFiles,
    private val stop: AtomicBoolean,
    private val log: (String) -> Unit,
) {
    private val info = s.info
    private val pattern = info.pattern!!
    private val roi = s.roi
    private val report = StringBuilder()
    private val minE = max(info.exposureRangeNs.first, 1_000L)
    private val maxE = min(info.exposureRangeNs.second, MAX_EXPOSURE_NS)

    private fun note(line: String) {
        report.appendLine(line)
        log(line)
    }

    private fun checkStop() {
        if (stop.get()) throw Stopped()
    }

    private fun timeoutMs(exposureNs: Long): Long = 20_000 + 10 * max(exposureNs, info.rawMinFrameNs) / 1_000_000

    private fun one(e: Long, iso: Int): Frame {
        s.setSettings(e, iso)
        return s.frames(1, timeoutMs(e))[0]
    }

    private fun meanFraction(f: Frame): Double = (Stats.mean(f.samples) - f.black) / (f.white - f.black)

    private class Level(val e: Long, val iso: Int, val frac: Double, val black: Double, val white: Int) {
        val range: Double get() = white - black
    }

    /** Finds the exposure that fills the sampled pixels to about half their range; raises ISO up to [isoLimit] when too dark. */
    private fun findLevel(startE: Long, startIso: Int, isoLimit: Int): Level {
        var iso = startIso
        var e = startE.coerceIn(minE, maxE)
        while (true) {
            var frac: Double
            var last: Frame
            var step = 0
            while (true) {
                checkStop()
                last = one(e, iso)
                frac = meanFraction(last)
                note("   exposure %.3f ms, ISO %d: %.1f %% of range (torch state %d)".format(e / 1e6, iso, frac * 100, last.flashState))
                if (frac in 0.42..0.58 || ++step >= 12) break
                val next = when {
                    frac >= 0.95 -> e / 8
                    frac <= 0.002 -> e * 8
                    else -> (e * 0.5 / frac).toLong()
                }.coerceIn(minE, maxE)
                if (next == e) break
                e = next
            }
            if (frac < 0.25 && e >= maxE && iso * 4 <= isoLimit) {
                iso *= 4
                note("   too dark at the longest exposure; trying ISO $iso")
                continue
            }
            return Level(e, iso, frac, last.black, last.white)
        }
    }

    private fun noteLevel(l: Level) =
        note("   operating point: exposure %.3f ms, ISO %d, black level %.1f, white level %d".format(l.e / 1e6, l.iso, l.black, l.white))

    /** Measures the photon transfer curve around [l] and fits it. */
    private fun curve(l: Level, csvName: String): PtcFit? {
        val factors = doubleArrayOf(0.05, 0.08, 0.12, 0.18, 0.27, 0.4, 0.6, 0.9, 1.25, 1.6)
        val exposures = factors.map { (l.e * it).toLong().coerceIn(minE, maxE) }.distinct()
        val points = ArrayList<PtcPoint>()
        val csv = StringBuilder("exposure_ms,iso,mean_dn,variance_dn2,samples\n")
        for (x in exposures) {
            checkStop()
            s.setSettings(x, l.iso)
            val fr = s.frames(2, timeoutMs(x))
            val ps = Stats.pair(fr[0].samples, fr[1].samples)
            val p = PtcPoint(fr[0].exposureNs, fr[0].iso, ps.mean - fr[0].black, ps.variance, ps.n)
            points += p
            csv.append("%.4f,%d,%.3f,%.4f,%d\n".format(Locale.US, p.exposureNs / 1e6, p.iso, p.mean, p.variance, p.n))
            note("   exposure %8.3f ms: mean %8.1f, variance %9.2f".format(p.exposureNs / 1e6, p.mean, p.variance))
        }
        files.writeText(csvName, csv.toString())
        return Ptc.fit(points, l.range)
    }

    private fun noteFit(fit: PtcFit) {
        note(
            "   fit: variance = %.4f x mean %+.2f   (R² = %.5f, %d points, brightness span %.1fx)"
                .format(fit.gain, fit.readVariance, fit.r2, fit.pointsUsed, fit.meanSpan),
        )
        if (fit.readVariance >= 0) {
            note("   sensor gain K = %.4f DN per electron, read noise %.2f DN".format(fit.gain, Math.sqrt(fit.readVariance)))
        } else {
            note("   sensor gain K = %.4f DN per electron; the fit gives a negative read noise variance, which a real sensor can't have".format(fit.gain))
        }
    }

    /** The checks a curve must pass to count as photon noise. */
    private fun curveHolds(fit: PtcFit): Boolean = fit.r2 >= 0.98 && fit.pointsUsed >= 6 && fit.meanSpan >= 4.0 && fit.gain > 0.0

    fun run(): Calibration {
        note("PNPC calibration ${files.id}")
        note("Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        report.append(info.describe())
        note("Region: ${roi.width} x ${roi.height} pixels at (${roi.x0}, ${roi.y0}), ${roi.sampleCount(pattern)} samples per frame")
        note("")

        // 1. Light level: fill the sampled pixels to about half their range.
        note("1. Light level")
        val isoLimit = if (info.maxAnalogIso > 0) min(info.maxAnalogIso, info.isoRange.second) else info.isoRange.second
        var level = findLevel(4_000_000L, info.isoRange.first, isoLimit)
        val reasons = mutableListOf<String>()
        if (level.frac > 0.75) reasons += "Too bright even at the shortest exposure. Put a second sheet of paper under the phone."
        if (level.frac < 0.25) reasons += "Too dark. Check that the torch comes on and the phone lies on its back on white paper."
        if (reasons.isNotEmpty()) return finish(reasons, level.iso, level.e, 0.0, 0.0, SampleWindow(0, 0), 0.0, 0, 0.0, 0.0)
        noteLevel(level)
        note("")

        // 2. Photon transfer curve.
        note("2. Photon transfer curve (mean signal vs temporal noise variance, in DN)")
        val firstFit = curve(level, "ptc.csv")
        if (firstFit == null) {
            reasons += "Too few usable points on the photon transfer curve."
            return finish(reasons, level.iso, level.e, 0.0, 0.0, SampleWindow(0, 0), 0.0, 0, 0.0, 0.0)
        }
        var fit: PtcFit = firstFit
        noteFit(fit)

        // 2b. Finer steps. At the lowest ISO one raw unit can stand for dozens of electrons: the
        // shot noise then spans only a few units, and few bits per sample are usable. More analog
        // gain makes the steps finer, up to about one unit per electron. Digital gain only stretches
        // coarse steps, so only ISOs the camera reports as analog are tried. The new curve must pass
        // the same checks, and it is used only if it gives more usable bits.
        val bitsBefore = EntropyModel.window(fit.gain, level.frac * level.range).bits
        if (fit.gain > 0.0 && fit.gain < 0.5 && info.maxAnalogIso > level.iso) {
            val target = min(info.maxAnalogIso.toDouble(), level.iso / fit.gain).toInt()
            if (target >= 2 * level.iso) {
                note("")
                note("2b. Finer steps: one raw unit is about %.0f electrons at ISO %d; trying ISO %d".format(1 / fit.gain, level.iso, target))
                val finer = findLevel(level.e * level.iso / target, target, target)
                if (finer.frac in 0.25..0.75) {
                    noteLevel(finer)
                    val finerFit = curve(finer, "ptc-iso$target.csv")
                    if (finerFit != null) {
                        noteFit(finerFit)
                        val bitsAfter = EntropyModel.window(finerFit.gain, finer.frac * finer.range).bits
                        if (bitsAfter > bitsBefore && curveHolds(finerFit)) {
                            note("   using ISO %d: %d usable bits per sample instead of %d".format(target, bitsAfter, bitsBefore))
                            level = finer
                            fit = finerFit
                        } else {
                            note("   no better: staying at ISO ${level.iso}")
                        }
                    }
                } else {
                    note("   couldn't set the light level at ISO $target: staying at ISO ${level.iso}")
                }
            }
        }
        val e = level.e
        val iso = level.iso
        val range = level.range
        if (fit.r2 < 0.98) reasons += "Noise doesn't grow in a straight line with brightness (R² %.4f < 0.98), so it isn't clearly photon noise.".format(fit.r2)
        if (fit.pointsUsed < 6) reasons += "Only ${fit.pointsUsed} usable curve points (need 6)."
        if (fit.meanSpan < 4.0) reasons += "Curve covers only a %.1fx brightness range (need 4x).".format(fit.meanSpan)
        if (fit.gain <= 0.0) reasons += "Curve slope is not positive."
        note("")

        // 3. Operating point: processing checks, sample bits, statistics.
        note("3. Operating point")
        checkStop()
        s.setSettings(e, iso)
        val op = s.frames(6, timeoutMs(e) * 2)
        val fps = (op.size - 1) / ((op.last().timestampNs - op.first().timestampNs) / 1e9)
        val (a, b, c, d) = op
        val mean = listOf(a, b, c, d).map { Stats.mean(it.samples) }.average() - a.black
        val d1 = Stats.difference(a.samples, b.samples)
        val d2 = Stats.difference(c.samples, d.samples)
        val perRow = pattern.perRow(roi.width)
        val corrH = Stats.horizontalCorrelation(d1, perRow)
        val corrV = Stats.verticalCorrelation(d1, perRow)
        val corrT = Stats.correlation(d1, d2)
        val pairAB = Stats.pair(a.samples, b.samples)
        val predicted = fit.gain * (pairAB.mean - a.black) + max(0.0, fit.readVariance)
        val shotShare = fit.gain * mean / (fit.gain * mean + max(0.0, fit.readVariance))
        note("   mean %.1f DN (%.0f %% of range), %.1f frames/s".format(mean, 100 * mean / range, fps))
        note("   noise variance %.2f, predicted by the curve %.2f (ratio %.3f); shot noise is %.1f %% of it".format(pairAB.variance, predicted, pairAB.variance / predicted, 100 * shotShare))
        note("   correlation of neighbouring pixels: across %+.4f, down %+.4f; between frames %+.4f".format(corrH, corrV, corrT))
        if (abs(corrH) >= 0.1 || abs(corrV) >= 0.1) reasons += "Neighbouring pixels are correlated (%.3f / %.3f): the raw data looks processed.".format(corrH, corrV)
        if (abs(corrT) >= 0.05) reasons += "Consecutive frames are correlated (%.3f): the raw data looks processed.".format(corrT)

        val window = EntropyModel.window(fit.gain, mean)
        val shotSigma = EntropyModel.shotSigmaDn(fit.gain, mean)
        note("   shot noise σ = %.2f DN, so each sample uses %d bits starting at bit %d".format(shotSigma, window.bits, window.shift))
        var mcv = 0.0
        if (window.bits >= 1) {
            val frames4 = listOf(a, b, c, d)
            val n = a.samples.size
            val bytes = ByteArray(4 * n)
            var k = 0
            for (f in frames4) for (v in f.samples) bytes[k++] = window.sample(v).toByte()
            mcv = Estimators.mostCommonValue(bytes, window.bits)
            files.file("samples-${window.bits}bit.bin").writeBytes(bytes)
            note("   NIST most-common-value estimate: %.4f of %d bits per sample (%d samples)".format(mcv, window.bits, bytes.size))
        }
        if (window.bits < 2) reasons += "Too little shot noise: only ${window.bits} usable bits per sample (need 2). Shot noise %.1f raw units at ISO %d, %.3f units per electron.".format(shotSigma, iso, fit.gain)
        if (window.bits >= 1 && mcv < 0.5 * window.bits) reasons += "The statistical estimate (%.3f bits) is below half of the %d sample bits.".format(mcv, window.bits)
        val credit = if (window.bits >= 1) EntropyModel.credit(window, mcv) else 0.0
        val outputBits = if (window.bits >= 1) ToeplitzExtractor.outputBitsFor(BLOCK_BITS * credit / window.bits) else 0
        note("   credited: %.3f bits per sample; extractor turns %d input bits into %d output bits".format(credit, BLOCK_BITS, max(0, outputBits)))
        if (credit > 0) {
            val rct = RepetitionCountTest(credit)
            val apt = AdaptiveProportionTest(credit)
            note("   health-test cutoffs: repetition count %d, adaptive proportion %d of %d".format(rct.cutoff, apt.cutoff, apt.window))
        }
        note("")

        // 4. Speed.
        note("4. Speed")
        var extractorMbps = 0.0
        if (reasons.isNotEmpty()) note("   skipped, because the checks above failed")
        if (outputBits > 0 && reasons.isEmpty()) {
            checkStop()
            extractorMbps = benchmark(outputBits, 3.0)
            val raw = info.rawSize!!
            val fullSamples = raw.width.toLong() * raw.height * pattern.perTile / 4
            val efficiency = outputBits / (BLOCK_BITS * credit / window.bits)
            val creditedFull = fps * fullSamples * credit / 1e6
            val creditedRoi = fps * roi.sampleCount(pattern) * credit / 1e6
            val achievable = min(creditedFull * efficiency, extractorMbps)
            note("   credited randomness: %.1f Mbit/s from the whole sensor, %.1f Mbit/s from the test region".format(creditedFull, creditedRoi))
            note("   extractor on ${threadCount()} cores: %.1f Mbit/s of output".format(extractorMbps))
            note("   a full app reading the whole sensor could output %.1f Mbit/s, limited by the %s".format(achievable, if (achievable < creditedFull * efficiency) "CPU" else "camera"))
            for ((label, bytes) in listOf("100 MB" to 100e6, "8 GB" to 8e9, "32 GB" to 32e9)) {
                note("   at that rate, %s takes %s".format(label, duration(bytes * 8 / (achievable * 1e6))))
            }
        }
        note("")
        return finish(reasons, iso, e, fit.gain, fit.readVariance, window, credit, outputBits, fps, extractorMbps)
    }

    private fun finish(
        reasons: List<String>, iso: Int, e: Long, gain: Double, readVar: Double, window: SampleWindow,
        credit: Double, outputBits: Int, fps: Double, extractorMbps: Double,
    ): Calibration {
        val pass = reasons.isEmpty() && outputBits > 0
        note(if (pass) "RESULT: PASS" else "RESULT: FAIL")
        reasons.forEach { note(" - $it") }
        files.writeText("report.txt", report.toString())
        return Calibration(pass, reasons, iso, e, gain, readVar, window, credit, outputBits, fps, extractorMbps)
    }

    companion object {
        const val BLOCK_BITS = 4096
        const val MAX_EXPOSURE_NS = 250_000_000L

        fun threadCount(): Int = max(1, Runtime.getRuntime().availableProcessors() - 1)

        /** Extractor output rate in Mbit/s on all but one core, on random input. */
        fun benchmark(outputBits: Int, seconds: Double): Double {
            val rnd = SecureRandom()
            val seed = LongArray(ToeplitzExtractor.seedWords(BLOCK_BITS, outputBits)) { rnd.nextLong() }
            val ex = ToeplitzExtractor(BLOCK_BITS, outputBits, seed)
            val blocks = AtomicLong()
            val start = System.nanoTime()
            val end = start + (seconds * 1e9).toLong()
            val threads = (0 until threadCount()).map {
                Thread {
                    val x = LongArray(BLOCK_BITS / 64) { rnd.nextLong() }
                    val out = LongArray(ex.outputWords)
                    while (System.nanoTime() < end) {
                        ex.extract(x, out)
                        x[0] = x[0] xor out[0]
                        blocks.incrementAndGet()
                    }
                }.apply { start() }
            }
            threads.forEach { it.join() }
            val elapsed = (System.nanoTime() - start) / 1e9
            return blocks.get() * outputBits / elapsed / 1e6
        }

        fun duration(seconds: Double): String = when {
            !seconds.isFinite() -> "never"
            seconds < 120 -> "%.0f s".format(seconds)
            seconds < 7200 -> "%.0f min".format(seconds / 60)
            seconds < 172800 -> "%.1f h".format(seconds / 3600)
            else -> "%.1f days".format(seconds / 86400)
        }
    }
}
