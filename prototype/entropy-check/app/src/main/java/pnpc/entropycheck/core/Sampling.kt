package pnpc.entropycheck.core

/**
 * Which pixels of each 2x2 colour-filter tile are sampled: the two green pixels on a Bayer
 * sensor (they get the most light from a white torch), or all four on a monochrome sensor.
 * Index into [use] is (y % 2) * 2 + (x % 2).
 */
class SamplePattern private constructor(private val use: BooleanArray, val name: String) {
    fun uses(x: Int, y: Int): Boolean = use[(y and 1) * 2 + (x and 1)]

    /** Sampled pixels per 2x2 tile. */
    val perTile: Int = use.count { it }

    /** Sampled pixels in one sensor row of the given width. */
    fun perRow(width: Int): Int = width * perTile / 4

    companion object {
        // Values of CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT.
        const val RGGB = 0
        const val GRBG = 1
        const val GBRG = 2
        const val BGGR = 3
        const val RGB = 4
        const val MONO = 5
        const val NIR = 6

        fun forArrangement(cfa: Int): SamplePattern? = when (cfa) {
            RGGB -> SamplePattern(booleanArrayOf(false, true, true, false), "RGGB (green)")
            BGGR -> SamplePattern(booleanArrayOf(false, true, true, false), "BGGR (green)")
            GRBG -> SamplePattern(booleanArrayOf(true, false, false, true), "GRBG (green)")
            GBRG -> SamplePattern(booleanArrayOf(true, false, false, true), "GBRG (green)")
            MONO -> SamplePattern(booleanArrayOf(true, true, true, true), "mono")
            NIR -> SamplePattern(booleanArrayOf(true, true, true, true), "near-infrared mono")
            else -> null
        }
    }
}

/** A sensor region with even coordinates and size, so it lines up with the 2x2 colour tiles. */
data class Roi(val x0: Int, val y0: Int, val width: Int, val height: Int) {
    init {
        require(x0 % 2 == 0 && y0 % 2 == 0 && width % 2 == 0 && height % 2 == 0) { "ROI must be even-aligned" }
    }

    fun sampleCount(pattern: SamplePattern): Int = pattern.perRow(width) * height

    companion object {
        /** Central square of at most [side] pixels. */
        fun centralSquare(sensorWidth: Int, sensorHeight: Int, side: Int): Roi {
            val s = minOf(side, sensorWidth, sensorHeight) and 1.inv()
            val x0 = ((sensorWidth - s) / 2) and 1.inv()
            val y0 = ((sensorHeight - s) / 2) and 1.inv()
            return Roi(x0, y0, s, s)
        }
    }
}

/**
 * Copies the sampled pixels of [roi] into a new array, row by row.
 * [readRow] fills `dst[0 until roi.width]` with the raw values of sensor row `y`, starting at `roi.x0`.
 */
fun extractSamples(roi: Roi, pattern: SamplePattern, readRow: (y: Int, dst: ShortArray) -> Unit): IntArray {
    val out = IntArray(roi.sampleCount(pattern))
    val row = ShortArray(roi.width)
    var k = 0
    for (dy in 0 until roi.height) {
        val y = roi.y0 + dy
        readRow(y, row)
        for (dx in 0 until roi.width) {
            if (pattern.uses(roi.x0 + dx, y)) out[k++] = row[dx].toInt() and 0xFFFF
        }
    }
    check(k == out.size)
    return out
}
