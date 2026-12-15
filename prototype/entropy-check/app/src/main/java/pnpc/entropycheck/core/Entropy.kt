package pnpc.entropycheck.core

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** One point of the photon transfer curve: mean signal above black, and temporal noise variance, in DN. */
data class PtcPoint(val exposureNs: Long, val iso: Int, val mean: Double, val variance: Double, val n: Int)

/**
 * Straight-line fit of variance = gain * mean + readVariance.
 * Shot noise makes the variance grow linearly with the signal; the slope is the sensor gain K
 * in digital units (DN) per electron.
 */
data class PtcFit(
    val gain: Double,
    val readVariance: Double,
    val r2: Double,
    val pointsUsed: Int,
    val meanSpan: Double,
)

object Ptc {
    /** Fits points whose mean lies between [lowFrac] and [highFrac] of the usable range. */
    fun fit(points: List<PtcPoint>, range: Double, lowFrac: Double = 0.02, highFrac: Double = 0.85): PtcFit? {
        val used = points.filter { it.mean > lowFrac * range && it.mean < highFrac * range }
        if (used.size < 3) return null
        val f = Stats.linearFit(
            used.map { it.mean }.toDoubleArray(),
            used.map { it.variance }.toDoubleArray(),
        )
        val span = used.maxOf { it.mean } / used.minOf { it.mean }
        return PtcFit(f.slope, f.intercept, f.r2, used.size, span)
    }
}

/** Which bits of each raw value form a sample: [bits] bits starting at bit [shift]. */
data class SampleWindow(val shift: Int, val bits: Int) {
    val mask: Int get() = (1 shl bits) - 1
    fun sample(raw: Int): Int = (raw ushr shift) and mask
}

object EntropyModel {
    fun log2(x: Double): Double = ln(x) / ln(2.0)

    /** Shot-noise standard deviation in DN for a mean signal (above black) in DN. */
    fun shotSigmaDn(gain: Double, mean: Double): Double = sqrt(max(0.0, gain * mean))

    /**
     * Picks the sample window from shot noise alone (read noise is ignored, so it is never credited).
     *
     * When gain K > 1, consecutive electron counts are K DN apart, so the lowest ceil(log2 K) bits are
     * skipped; the remaining lattice spacing is then at most one unit. The window then holds
     * floor(log2 sigma) bits, where sigma is the shot noise in those units. Because one standard
     * deviation of shot noise spans the whole window, the window's value is close to uniform whatever
     * fixed offset the pixel has.
     */
    fun window(gain: Double, mean: Double): SampleWindow {
        val shift = if (gain <= 1.0) 0 else ceil(log2(gain)).toInt()
        val sigma = shotSigmaDn(gain, mean) / 2.0.pow(shift)
        val bits = if (sigma < 1.0) 0 else floor(log2(sigma)).toInt().coerceIn(0, 8)
        return SampleWindow(shift, bits)
    }

    /** True while the current mean still gives at least the window's bits of shot noise. */
    fun windowHolds(w: SampleWindow, gain: Double, mean: Double): Boolean =
        shotSigmaDn(gain, mean) / 2.0.pow(w.shift) >= 2.0.pow(w.bits)

    /** Credited min-entropy per sample: half the window, or the statistical estimate if lower. */
    fun credit(window: SampleWindow, statisticalEstimate: Double): Double =
        min(0.5 * window.bits, statisticalEstimate)
}

/** Entropy estimators from NIST SP 800-90B, section 6.3. */
object Estimators {
    /** 6.3.1 Most Common Value estimate, in bits per sample. */
    fun mostCommonValue(samples: ByteArray, bits: Int): Double {
        require(bits in 1..8 && samples.size > 1)
        val counts = LongArray(1 shl bits)
        for (s in samples) counts[s.toInt() and 0xFF]++
        val l = samples.size.toDouble()
        val p = counts.max() / l
        val pu = min(1.0, p + 2.576 * sqrt(p * (1 - p) / (l - 1)))
        return -EntropyModel.log2(pu)
    }
}

/** Continuous health tests from NIST SP 800-90B, section 4.4, with false-alarm probability 2^-20. */
class RepetitionCountTest(entropyPerSample: Double) {
    val cutoff: Int = 1 + ceil(20.0 / entropyPerSample).toInt()
    private var last = -1
    private var run = 0

    /** Returns true if this sample makes the test fail. */
    fun feed(x: Int): Boolean {
        if (x == last) {
            run++
        } else {
            last = x
            run = 1
        }
        return run >= cutoff
    }
}

class AdaptiveProportionTest(entropyPerSample: Double, val window: Int = 512) {
    val cutoff: Int = aptCutoff(window, entropyPerSample)
    private var first = 0
    private var count = 0
    private var seen = 0

    /** Returns true if this sample makes the test fail. */
    fun feed(x: Int): Boolean {
        if (seen == 0) {
            first = x
            count = 1
            seen = 1
            return false
        }
        if (x == first) count++
        seen++
        val fail = count >= cutoff
        if (seen == window) seen = 0
        return fail
    }

    companion object {
        /**
         * Cutoff C = 1 + CRITBINOM(W, 2^-H, 1 - 2^-20): one more than the smallest k with
         * P(X <= k) >= 1 - 2^-20 for X ~ Binomial(W, 2^-H). The upper tail is summed from the top
         * to avoid cancellation.
         */
        fun aptCutoff(w: Int, h: Double): Int {
            val p = 2.0.pow(-h)
            val logRatio = ln(p) - ln(1 - p)
            val logPmf = DoubleArray(w + 1)
            logPmf[0] = w * ln(1 - p)
            for (i in 0 until w) logPmf[i + 1] = logPmf[i] + ln((w - i).toDouble() / (i + 1)) + logRatio
            val alpha = 2.0.pow(-20)
            var tail = 0.0 // P(X > k)
            var k = w
            while (k > 0) {
                val next = tail + kotlin.math.exp(logPmf[k]) // P(X > k - 1)
                if (next > alpha) break
                tail = next
                k--
            }
            return 1 + k
        }
    }
}
