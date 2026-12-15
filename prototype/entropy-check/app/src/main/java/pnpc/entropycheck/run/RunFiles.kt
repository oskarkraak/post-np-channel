package pnpc.entropycheck.run

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The files of one calibration or overnight run, in the app's own folder until exported. */
class RunFiles(val dir: File) {
    init {
        dir.mkdirs()
    }

    val id: String get() = dir.name

    fun file(name: String) = File(dir, name)
    fun writeText(name: String, text: String) = file(name).writeText(text)
    fun appendText(name: String, text: String) = file(name).appendText(text)
    fun stream(name: String): OutputStream = BufferedOutputStream(file(name).outputStream(), 1 shl 16)

    companion object {
        /** A new run folder named after the current time. */
        fun create(context: Context): RunFiles =
            RunFiles(File(context.getExternalFilesDir(null), "runs/" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())))

        fun latest(context: Context): File? =
            File(context.getExternalFilesDir(null), "runs").listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }

        /** Copies a run folder to Download/PNPC-entropy/<run>. Returns the folder shown to the user. */
        fun export(context: Context, dir: File): String {
            val resolver = context.contentResolver
            val relative = "Download/PNPC-entropy/${dir.name}"
            for (f in dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                    put(MediaStore.Downloads.MIME_TYPE, mime(f.name))
                    put(MediaStore.Downloads.RELATIVE_PATH, relative)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("could not create ${f.name} in Downloads")
                resolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            return relative
        }

        private fun mime(name: String) = when {
            name.endsWith(".txt") -> "text/plain"
            name.endsWith(".csv") -> "text/csv"
            else -> "application/octet-stream"
        }
    }
}

/** Battery and thermal state, for the overnight log. */
data class DeviceStatus(val batteryTempC: Double, val batteryPercent: Int, val charging: Boolean, val thermal: Int) {
    val thermalName: String
        get() = when (thermal) {
            PowerManager.THERMAL_STATUS_NONE -> "none"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
            else -> "unknown"
        }

    companion object {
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
