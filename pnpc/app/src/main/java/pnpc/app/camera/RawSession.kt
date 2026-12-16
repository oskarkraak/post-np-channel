package pnpc.app.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import pnpc.app.entropy.Roi
import pnpc.app.entropy.extractSamples
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

/**
 * A camera session that streams RAW_SENSOR frames with manual exposure, manual ISO and the torch on.
 * Frames are matched to their capture results by timestamp. Call everything except [close]
 * from a worker thread, never from the main thread.
 */
class RawSession(private val manager: CameraManager, val info: CameraInfo, val roi: Roi) : FrameSource, AutoCloseable {
    private val thread = HandlerThread("raw-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val pattern = info.pattern!!

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    private val frames = ArrayBlockingQueue<Frame>(3)
    private val lock = Any()
    private val pendingSamples = HashMap<Long, IntArray>()
    private val pendingResults = HashMap<Long, TotalCaptureResult>()

    private val dropped = AtomicLong()

    override val exposureRangeNs: Pair<Long, Long> get() = info.exposureRangeNs

    override fun droppedFrames(): Long = dropped.get()

    @Volatile
    override var error: String? = null
        private set

    @Volatile
    private var requestedExposureNs = 0L

    @Volatile
    private var requestedIso = 0

    @Volatile
    private var requestedTorch = true

    @SuppressLint("MissingPermission")
    fun open(timeoutMs: Long = 8000) {
        val opened = CountDownLatch(1)
        manager.openCamera(info.id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                device = d
                opened.countDown()
            }

            override fun onDisconnected(d: CameraDevice) {
                error = "the camera was disconnected (another app or the system took it)"
                d.close()
                opened.countDown()
            }

            override fun onError(d: CameraDevice, code: Int) {
                error = "camera error $code"
                d.close()
                opened.countDown()
            }
        }, handler)
        if (!opened.await(timeoutMs, TimeUnit.MILLISECONDS) || device == null) {
            throw IllegalStateException(error ?: "the camera did not open")
        }

        val size = info.rawSize!!
        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 4)
        r.setOnImageAvailableListener({ onImage(it) }, handler)
        reader = r

        val configured = CountDownLatch(1)
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(r.surface)),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    configured.countDown()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    error = "the camera refused the raw capture session"
                    configured.countDown()
                }
            },
        )
        device!!.createCaptureSession(config)
        if (!configured.await(timeoutMs, TimeUnit.MILLISECONDS) || session == null) {
            throw IllegalStateException(error ?: "the capture session did not start")
        }
    }

    /** Starts streaming with these settings and the torch on. Frames from earlier settings are discarded. */
    override fun setSettings(exposureNs: Long, iso: Int, torch: Boolean) {
        val d = device ?: throw IllegalStateException(error ?: "camera not open")
        val s = session ?: throw IllegalStateException(error ?: "session not open")
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
        b.addTarget(reader!!.surface)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(info.rawMinFrameNs, exposureNs))
        b.set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        if (info.noiseReductionOff) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        if (info.hotPixelOff) b.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)
        requestedExposureNs = exposureNs
        requestedIso = iso
        requestedTorch = torch
        s.setRepeatingRequest(b.build(), captureCallback, handler)
        frames.clear()
    }

    /** True if the frame was taken with the settings last requested (within 3 %). */
    override fun matchesRequest(f: Frame): Boolean =
        abs(f.exposureNs - requestedExposureNs) <= max(requestedExposureNs * 3 / 100, 20_000L) &&
            abs(f.iso - requestedIso) <= max(requestedIso * 3 / 100, 1)

    override fun nextFrame(timeoutMs: Long): Frame? = frames.poll(timeoutMs, TimeUnit.MILLISECONDS)

    /** [count] consecutive-enough frames taken with the requested settings. */
    fun frames(count: Int, timeoutMs: Long): List<Frame> {
        val out = ArrayList<Frame>(count)
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: Frame? = null
        while (out.size < count) {
            val left = deadline - System.currentTimeMillis()
            error?.let { throw IllegalStateException(it) }
            if (left <= 0) {
                val seen = last?.let { "exposure %.3f ms, ISO %d".format(it.exposureNs / 1e6, it.iso) } ?: "no frames"
                throw IllegalStateException(
                    "timed out waiting for frames at exposure %.3f ms, ISO %d (last seen: %s)"
                        .format(requestedExposureNs / 1e6, requestedIso, seen),
                )
            }
            val f = frames.poll(left, TimeUnit.MILLISECONDS) ?: continue
            last = f
            if (matchesRequest(f)) out.add(f)
        }
        return out
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            synchronized(lock) {
                val samples = pendingSamples.remove(ts)
                if (samples != null) deliver(samples, ts, result) else {
                    pendingResults[ts] = result
                    trim(pendingResults)
                }
            }
        }
    }

    private fun onImage(r: ImageReader) {
        val img = try {
            r.acquireNextImage()
        } catch (e: IllegalStateException) {
            null
        } ?: return
        val ts: Long
        val samples: IntArray
        try {
            ts = img.timestamp
            samples = read(img)
        } finally {
            img.close()
        }
        synchronized(lock) {
            val result = pendingResults.remove(ts)
            if (result != null) deliver(samples, ts, result) else {
                pendingSamples[ts] = samples
                trim(pendingSamples)
            }
        }
    }

    private fun read(img: Image): IntArray {
        val plane = img.planes[0]
        val buf = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        return extractSamples(roi, pattern) { y, dst ->
            val base = y * rowStride + roi.x0 * pixelStride
            if (pixelStride == 2) {
                buf.position(base)
                buf.asShortBuffer().get(dst, 0, roi.width)
            } else {
                for (dx in 0 until roi.width) dst[dx] = buf.getShort(base + dx * pixelStride)
            }
        }
    }

    private fun deliver(samples: IntArray, ts: Long, result: TotalCaptureResult) {
        val dynBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val used = (0 until 4).filter { pattern.uses(it % 2, it / 2) }
        val black = used.map { i -> dynBlack?.getOrNull(i)?.toDouble() ?: info.blackLevels[i].toDouble() }.average()
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: info.whiteLevel
        val f = Frame(
            samples = samples,
            timestampNs = ts,
            exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
            black = black,
            white = white,
            flashState = result.get(CaptureResult.FLASH_STATE) ?: -1,
        )
        if (!frames.offer(f)) {
            frames.poll()
            dropped.incrementAndGet()
            frames.offer(f)
        }
    }

    private fun <T> trim(map: HashMap<Long, T>) {
        while (map.size > 8) map.remove(map.keys.min())
    }

    override fun pause() {
        closeCamera()
    }

    override fun resume() {
        error = null
        frames.clear()
        synchronized(lock) {
            pendingSamples.clear()
            pendingResults.clear()
        }
        open()
        if (requestedExposureNs > 0) setSettings(requestedExposureNs, requestedIso, requestedTorch)
    }

    override fun close() {
        closeCamera()
        thread.quitSafely()
    }

    private fun closeCamera() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        try {
            device?.close()
        } catch (_: Exception) {
        }
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        session = null
        device = null
        reader = null
    }
}
