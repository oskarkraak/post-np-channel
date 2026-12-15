package pnpc.entropycheck.core

import kotlin.math.sqrt

/** Mean signal and temporal noise variance from two frames taken with the same settings. */
data class PairStats(val mean: Double, val variance: Double, val n: Int)

data class LineFit(val slope: Double, val intercept: Double, val r2: Double)

object Stats {
    fun mean(a: IntArray): Double {
        var s = 0L
        for (v in a) s += v
        return s.toDouble() / a.size
    }

    /**
     * Mean of both frames, and the temporal noise variance per frame: var(a - b) / 2.
     * The difference cancels everything that is the same in both frames (illumination pattern,
     * fixed-pattern noise), and subtracting its mean cancels a uniform brightness change.
     */
    fun pair(a: IntArray, b: IntArray): PairStats {
        require(a.size == b.size && a.size > 1)
        var sum = 0L
        var dSum = 0L
        for (i in a.indices) {
            sum += a[i] + b[i]
            dSum += a[i] - b[i]
        }
        val dMean = dSum.toDouble() / a.size
        var ss = 0.0
        for (i in a.indices) {
            val d = (a[i] - b[i]) - dMean
            ss += d * d
        }
        return PairStats(sum.toDouble() / (2 * a.size), ss / (a.size - 1) / 2.0, a.size)
    }

    fun difference(a: IntArray, b: IntArray): IntArray = IntArray(a.size) { a[it] - b[it] }

    /** Pearson correlation of x[i] and y[i] over the index pairs produced by [pairs]. */
    private inline fun correlation(pairs: (visit: (Int, Int) -> Unit) -> Unit, x: IntArray, y: IntArray): Double {
        var n = 0L
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var syy = 0.0
        var sxy = 0.0
        pairs { i, j ->
            val a = x[i].toDouble()
            val b = y[j].toDouble()
            n++
            sx += a; sy += b; sxx += a * a; syy += b * b; sxy += a * b
        }
        if (n < 2) return 0.0
        val cov = sxy - sx * sy / n
        val vx = sxx - sx * sx / n
        val vy = syy - sy * sy / n
        if (vx <= 0.0 || vy <= 0.0) return 0.0
        return cov / sqrt(vx * vy)
    }

    /** Correlation between each sample and the next same-colour sample in its sensor row. */
    fun horizontalCorrelation(d: IntArray, perRow: Int): Double = correlation({ visit ->
        var i = 0
        while (i + 1 < d.size) {
            if ((i + 1) % perRow != 0) visit(i, i + 1)
            i++
        }
    }, d, d)

    /** Correlation between each sample and the same-colour sample two sensor rows down. */
    fun verticalCorrelation(d: IntArray, perRow: Int): Double {
        val lag = 2 * perRow
        return correlation({ visit -> for (i in 0 until d.size - lag) visit(i, i + lag) }, d, d)
    }

    /** Correlation between two equally long arrays, element by element. */
    fun correlation(x: IntArray, y: IntArray): Double {
        require(x.size == y.size)
        return correlation({ visit -> for (i in x.indices) visit(i, i) }, x, y)
    }

    fun linearFit(xs: DoubleArray, ys: DoubleArray): LineFit {
        require(xs.size == ys.size && xs.size >= 2)
        val n = xs.size
        val mx = xs.average()
        val my = ys.average()
        var sxx = 0.0
        var sxy = 0.0
        var syy = 0.0
        for (i in 0 until n) {
            val dx = xs[i] - mx
            val dy = ys[i] - my
            sxx += dx * dx; sxy += dx * dy; syy += dy * dy
        }
        val slope = sxy / sxx
        val intercept = my - slope * mx
        val r2 = if (syy == 0.0) 1.0 else (sxy * sxy) / (sxx * syy)
        return LineFit(slope, intercept, r2)
    }
}
