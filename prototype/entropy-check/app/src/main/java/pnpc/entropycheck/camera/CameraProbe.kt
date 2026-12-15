package pnpc.entropycheck.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Size
import pnpc.entropycheck.core.SamplePattern

/** What the test needs to know about one camera. */
data class CameraInfo(
    val id: String,
    val facingBack: Boolean,
    val hardwareLevel: String,
    val hasRaw: Boolean,
    val hasManualSensor: Boolean,
    val hasFlash: Boolean,
    val cfa: Int,
    val pattern: SamplePattern?,
    val rawSize: Size?,
    val rawMinFrameNs: Long,
    val whiteLevel: Int,
    val blackLevels: IntArray,
    val exposureRangeNs: Pair<Long, Long>,
    val isoRange: Pair<Int, Int>,
    val maxAnalogIso: Int,
    val noiseReductionOff: Boolean,
    val hotPixelOff: Boolean,
) {
    val usable: Boolean
        get() = facingBack && hasRaw && hasManualSensor && hasFlash && pattern != null && rawSize != null

    fun problems(): List<String> = buildList {
        if (!facingBack) add("not a rear camera")
        if (!hasRaw) add("no raw sensor frames (RAW capability)")
        if (!hasManualSensor) add("no manual exposure control (MANUAL_SENSOR capability)")
        if (!hasFlash) add("no torch on this camera")
        if (pattern == null) add("unsupported colour filter layout ($cfa)")
        if (rawSize == null) add("no RAW_SENSOR output size")
    }

    fun describe(): String = buildString {
        appendLine("Camera $id (${if (facingBack) "rear" else "front/external"}), hardware level $hardwareLevel")
        appendLine("  raw frames: ${yes(hasRaw)}, manual exposure: ${yes(hasManualSensor)}, torch: ${yes(hasFlash)}")
        appendLine("  colour filter: ${pattern?.name ?: "unsupported ($cfa)"}")
        if (rawSize != null) {
            val fps = if (rawMinFrameNs > 0) "%.1f".format(1e9 / rawMinFrameNs) else "?"
            appendLine("  raw size: ${rawSize.width} x ${rawSize.height}, up to $fps frames/s")
        }
        appendLine("  white level: $whiteLevel, black levels: ${blackLevels.joinToString("/")}")
        appendLine(
            "  exposure: %.3f ms to %.0f ms, ISO %d to %d (analog up to %d)".format(
                exposureRangeNs.first / 1e6, exposureRangeNs.second / 1e6,
                isoRange.first, isoRange.second, maxAnalogIso,
            ),
        )
        appendLine("  noise reduction can be turned off: ${yes(noiseReductionOff)}, hot-pixel correction off: ${yes(hotPixelOff)}")
        if (!usable) appendLine("  NOT USABLE: ${problems().joinToString("; ")}")
    }

    private fun yes(b: Boolean) = if (b) "yes" else "no"
}

object CameraProbe {
    fun all(manager: CameraManager): List<CameraInfo> = manager.cameraIdList.map { info(manager, it) }

    /** The first usable rear camera, preferring the largest raw size. */
    fun best(manager: CameraManager): CameraInfo? =
        all(manager).filter { it.usable }.maxByOrNull { it.rawSize!!.width.toLong() * it.rawSize.height }

    fun info(manager: CameraManager, id: String): CameraInfo {
        val c = manager.getCameraCharacteristics(id)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
        val rawSize = rawSizes?.maxByOrNull { it.width.toLong() * it.height }
        val minFrame = if (map != null && rawSize != null) map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rawSize) else 0L
        val cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: -1
        val black = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val blackLevels = IntArray(4) { i -> black?.getOffsetForIndex(i % 2, i / 2) ?: 0 }
        val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
        val hp = c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0)
        val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "unknown"
        }
        return CameraInfo(
            id = id,
            facingBack = c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK,
            hardwareLevel = level,
            hasRaw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps,
            hasManualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps,
            hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            cfa = cfa,
            pattern = SamplePattern.forArrangement(cfa),
            rawSize = rawSize,
            rawMinFrameNs = minFrame,
            whiteLevel = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 0,
            blackLevels = blackLevels,
            exposureRangeNs = Pair(exp?.lower ?: 0L, exp?.upper ?: 0L),
            isoRange = Pair(iso?.lower ?: 0, iso?.upper ?: 0),
            maxAnalogIso = c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: 0,
            noiseReductionOff = CameraMetadata.NOISE_REDUCTION_MODE_OFF in nr,
            hotPixelOff = CameraMetadata.HOT_PIXEL_MODE_OFF in hp,
        )
    }
}
