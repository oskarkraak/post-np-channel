package pnpc.entropycheck.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

class ToeplitzTest {
    private fun naive(seedBits: BooleanArray, x: BooleanArray, m: Int) = BooleanArray(m) { i ->
        var acc = false
        for (j in x.indices) if (seedBits[i + j] && x[j]) acc = !acc
        acc
    }

    private fun bits(words: LongArray, n: Int) = BooleanArray(n) { (words[it ushr 6] ushr (it and 63)) and 1L == 1L }

    @Test
    fun matchesBitByBitDefinition() {
        val rnd = Random(1)
        for ((n, m) in listOf(64 to 1, 64 to 64, 128 to 70, 256 to 200, 4096 to 1920)) {
            val seed = LongArray(ToeplitzExtractor.seedWords(n, m)) { rnd.nextLong() }
            val ex = ToeplitzExtractor(n, m, seed)
            repeat(5) {
                val x = LongArray(n / 64) { rnd.nextLong() }
                val out = LongArray(ex.outputWords)
                ex.extract(x, out)
                val expected = naive(bits(seed, seed.size * 64), bits(x, n), m)
                assertArrayEquals("n=$n m=$m", expected, bits(out, m))
                // Bits beyond m stay clear.
                for (i in m until out.size * 64) assertFalse((out[i ushr 6] ushr (i and 63)) and 1L == 1L)
            }
        }
    }

    @Test
    fun isLinearOverGf2() {
        val rnd = Random(2)
        val ex = ToeplitzExtractor(512, 300, LongArray(ToeplitzExtractor.seedWords(512, 300)) { rnd.nextLong() })
        val x = LongArray(8) { rnd.nextLong() }
        val y = LongArray(8) { rnd.nextLong() }
        val xy = LongArray(8) { x[it] xor y[it] }
        val ox = LongArray(ex.outputWords); val oy = LongArray(ex.outputWords); val oxy = LongArray(ex.outputWords)
        ex.extract(x, ox); ex.extract(y, oy); ex.extract(xy, oxy)
        for (i in ox.indices) assertEquals(ox[i] xor oy[i], oxy[i])
    }

    @Test
    fun outputSizeFollowsLeftoverHashLemma() {
        assertEquals(1920, ToeplitzExtractor.outputBitsFor(2048.0))
        assertEquals(-128, ToeplitzExtractor.outputBitsFor(0.0))
    }
}

class HealthTestsTest {
    @Test
    fun cutoffsMatchIndependentBinomialComputation() {
        // Reference values computed separately in Python (exact binomial tail, alpha = 2^-20);
        // they agree with Table 2 of NIST SP 800-90B where it lists them.
        val apt = mapOf(0.5 to 410, 1.0 to 311, 1.5 to 234, 2.0 to 177, 3.0 to 103, 4.0 to 62, 6.0 to 25, 8.0 to 13)
        for ((h, c) in apt) assertEquals("APT H=$h", c, AdaptiveProportionTest(h).cutoff)
        assertEquals(589, AdaptiveProportionTest.aptCutoff(1024, 1.0))
        val rct = mapOf(0.5 to 41, 1.0 to 21, 1.5 to 15, 2.0 to 11, 3.0 to 8, 4.0 to 6, 8.0 to 4)
        for ((h, c) in rct) assertEquals("RCT H=$h", c, RepetitionCountTest(h).cutoff)
    }

    @Test
    fun repetitionCountFailsOnlyOnLongRuns() {
        val t = RepetitionCountTest(2.0) // cutoff 11
        repeat(10) { assertFalse(t.feed(5)) }
        assertTrue(t.feed(5))
        assertFalse(t.feed(6))
    }

    @Test
    fun adaptiveProportionCatchesStuckSourceButNotUniformOne() {
        val stuck = AdaptiveProportionTest(1.5)
        var failed = false
        repeat(512) { if (stuck.feed(3)) failed = true }
        assertTrue(failed)

        val ok = AdaptiveProportionTest(1.5)
        val rnd = Random(3)
        var fails = 0
        repeat(512 * 2000) { if (ok.feed(rnd.nextInt(8))) fails++ }
        assertEquals(0, fails)
    }
}

class EstimatorsTest {
    @Test
    fun mostCommonValue() {
        assertEquals(0.0, Estimators.mostCommonValue(ByteArray(1000) { 2 }, 3), 1e-12)
        val rnd = Random(4)
        val uniform = ByteArray(2_000_000) { rnd.nextInt(8).toByte() }
        val h = Estimators.mostCommonValue(uniform, 3)
        assertTrue("got $h", h in 2.98..3.0)
    }
}

/** Synthetic sensor: Poisson shot noise in electrons, gain K, Gaussian read noise, fixed per-pixel offsets. */
private class FakeSensor(val gain: Double, val readSigma: Double, seed: Long) {
    val rnd = Random(seed)
    fun poisson(lambda: Double): Int {
        if (lambda < 50) {
            val l = exp(-lambda)
            var k = 0
            var p = 1.0
            do { k++; p *= rnd.nextDouble() } while (p > l)
            return k - 1
        }
        return maxOf(0, (lambda + sqrt(lambda) * rnd.nextGaussian()).roundToInt())
    }

    fun frame(meanDn: Double, offsets: IntArray): IntArray = IntArray(offsets.size) {
        val electrons = poisson(meanDn / gain)
        (offsets[it] + electrons * gain + readSigma * rnd.nextGaussian()).roundToInt().coerceAtLeast(0)
    }
}

class EntropyModelTest {
    @Test
    fun windowFromShotNoise() {
        assertEquals(SampleWindow(0, 3), EntropyModel.window(0.2, 500.0)) // sigma 10
        assertEquals(SampleWindow(0, 5), EntropyModel.window(0.68, 2000.0)) // sigma 36.9
        assertEquals(SampleWindow(1, 4), EntropyModel.window(2.0, 800.0)) // sigma 40 DN, 20 in units of 2 DN
        assertEquals(SampleWindow(0, 0), EntropyModel.window(0.1, 5.0))
        assertEquals(1.5, EntropyModel.credit(SampleWindow(0, 3), 2.99), 1e-12)
        assertEquals(1.2, EntropyModel.credit(SampleWindow(0, 3), 1.2), 1e-12)
    }

    /** Chi-square statistic of the window values against uniform. */
    private fun chiSquare(values: IntArray, bins: Int): Double {
        val counts = IntArray(bins)
        for (v in values) counts[v]++
        val e = values.size.toDouble() / bins
        return counts.sumOf { (it - e) * (it - e) / e }
    }

    @Test
    fun windowBitsAreUniformFromShotNoiseAlone() {
        // No read noise at all, so any uniformity comes from shot noise. Offsets differ per pixel.
        for ((gain, mean) in listOf(0.2 to 500.0, 0.68 to 1500.0, 2.0 to 800.0, 3.0 to 900.0)) {
            val sensor = FakeSensor(gain, 0.0, 5)
            val offsets = IntArray(200_000) { sensor.rnd.nextInt(1000) }
            val raw = sensor.frame(mean, offsets)
            val w = EntropyModel.window(gain, mean)
            assertTrue(w.bits >= 2)
            val chi = chiSquare(IntArray(raw.size) { w.sample(raw[it]) }, 1 shl w.bits)
            // 99.9th percentile of chi-square with up to 15 degrees of freedom is below 38.
            assertTrue("K=$gain window=$w chi2=$chi", chi < 38.0)
        }
    }

    @Test
    fun windowWouldNotBeUniformWithoutTheGainShift() {
        // With K = 2, raw values step in 2s, so the lowest bit never changes.
        val sensor = FakeSensor(2.0, 0.0, 6)
        val raw = sensor.frame(800.0, IntArray(200_000))
        val chi = chiSquare(IntArray(raw.size) { raw[it] and 15 }, 16)
        assertTrue("chi2=$chi", chi > 1000.0)
    }
}

class PtcTest {
    @Test
    fun recoversGainAndReadNoise() {
        val gain = 0.45
        val readSigma = 2.0
        val sensor = FakeSensor(gain, readSigma, 7)
        val offsets = IntArray(100_000) { 64 }
        val points = listOf(25.0, 40.0, 80.0, 150.0, 300.0, 500.0, 700.0).map { mean ->
            val a = sensor.frame(mean, offsets)
            val b = sensor.frame(mean, offsets)
            val ps = Stats.pair(a, b)
            PtcPoint(0, 100, ps.mean - 64, ps.variance, ps.n)
        }
        val fit = Ptc.fit(points, 1000.0)!!
        assertEquals(gain, fit.gain, 0.02)
        assertEquals(readSigma * readSigma + 1.0 / 12, fit.readVariance, 1.0)
        assertTrue(fit.r2 > 0.999)
        assertEquals(7, fit.pointsUsed)
    }
}

class SamplingTest {
    @Test
    fun greenPixelsPerLayout() {
        val rggb = SamplePattern.forArrangement(SamplePattern.RGGB)!!
        assertTrue(rggb.uses(1, 0) && rggb.uses(0, 1))
        assertFalse(rggb.uses(0, 0) || rggb.uses(1, 1))
        val grbg = SamplePattern.forArrangement(SamplePattern.GRBG)!!
        assertTrue(grbg.uses(0, 0) && grbg.uses(1, 1))
        assertEquals(4, SamplePattern.forArrangement(SamplePattern.MONO)!!.perTile)
        assertEquals(null, SamplePattern.forArrangement(SamplePattern.RGB))
    }

    @Test
    fun extractsGreenSamplesRowByRow() {
        val w = 8
        val h = 6
        val sensor = Array(h) { y -> ShortArray(w) { x -> (y * 100 + x).toShort() } }
        val roi = Roi(2, 2, 4, 2)
        val pattern = SamplePattern.forArrangement(SamplePattern.RGGB)!!
        val s = extractSamples(roi, pattern) { y, dst -> System.arraycopy(sensor[y], roi.x0, dst, 0, roi.width) }
        // Row 2 (even): green at odd x = 3, 5. Row 3 (odd): green at even x = 2, 4.
        assertArrayEquals(intArrayOf(203, 205, 302, 304), s)
    }

    @Test
    fun centralSquareIsEvenAligned() {
        val r = Roi.centralSquare(4033, 3025, 1024)
        assertEquals(Roi(1504, 1000, 1024, 1024), r)
        assertEquals(Roi(0, 0, 100, 100), Roi.centralSquare(101, 100, 1024))
    }
}

class StatsTest {
    @Test
    fun pairRemovesFixedPatternAndBrightnessShift() {
        val rnd = Random(8)
        val pattern = IntArray(50_000) { rnd.nextInt(500) }
        val a = IntArray(pattern.size) { pattern[it] + (3 * rnd.nextGaussian()).roundToInt() }
        val b = IntArray(pattern.size) { pattern[it] + 20 + (3 * rnd.nextGaussian()).roundToInt() }
        val ps = Stats.pair(a, b)
        assertEquals(9.0 + 1.0 / 12, ps.variance, 0.3)
    }

    @Test
    fun correlationsOfIndependentNoiseAreNearZero() {
        val rnd = Random(9)
        val d = IntArray(512 * 512) { rnd.nextInt(41) - 20 }
        assertTrue(abs(Stats.horizontalCorrelation(d, 512)) < 0.01)
        assertTrue(abs(Stats.verticalCorrelation(d, 512)) < 0.01)
        // Smoothing (like noise reduction) shows up clearly.
        val smoothed = IntArray(d.size) { if (it + 1 < d.size) d[it] + d[it + 1] else d[it] }
        assertTrue(Stats.horizontalCorrelation(smoothed, 512) > 0.4)
    }
}

class BitPackingTest {
    @Test
    fun packsSamplesLsbFirstAcrossWords() {
        val blocks = ArrayList<LongArray>()
        val p = BitPacker(128) { blocks += it.copyOf() }
        // 3-bit samples: 64 / 3 is not whole, so samples straddle word boundaries.
        val values = IntArray(43) { it % 8 }
        for (v in values) p.add(v, 3)
        assertEquals(1, blocks.size) // 43 * 3 = 129 bits: one full block, one bit left over
        for ((i, v) in values.take(42).withIndex()) {
            var got = 0
            for (b in 0 until 3) {
                val pos = i * 3 + b
                if ((blocks[0][pos ushr 6] ushr (pos and 63)) and 1L == 1L) got = got or (1 shl b)
            }
            assertEquals(v, got)
        }
        val last = (blocks[0][1] ushr 62) and 3L // bits 126, 127 hold the low two bits of sample 42
        assertEquals((values[42] and 3).toLong(), last)
    }

    @Test
    fun writerStopsAtCap() {
        val bytes = ByteArrayOutputStream()
        val w = BitWriter(bytes, 3)
        w.write(longArrayOf(-1L), 64)
        w.close()
        assertEquals(3, bytes.size())
        assertTrue(bytes.toByteArray().all { it == 0xFF.toByte() })
    }
}
