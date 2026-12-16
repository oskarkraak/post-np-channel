package pnpc.app.camera

/** One raw frame: the sampled pixels of the region of interest, plus the settings the camera reports. */
class Frame(
    val samples: IntArray,
    val timestampNs: Long,
    val exposureNs: Long,
    val iso: Int,
    val black: Double,
    val white: Int,
    val flashState: Int,
)

/** A stream of raw frames with settable exposure: the camera, or a simulated sensor in tests. */
interface FrameSource {
    val exposureRangeNs: Pair<Long, Long>

    /** Set when the source has failed for good. */
    val error: String?

    /** Frames thrown away because nobody took them in time. */
    fun droppedFrames(): Long

    /** Switches to these settings, with the torch on. Frames from earlier settings may still arrive. */
    fun setSettings(exposureNs: Long, iso: Int, torch: Boolean = true)

    /** True if the frame was taken with the settings last requested. */
    fun matchesRequest(f: Frame): Boolean

    /** The next frame of any settings, or null after [timeoutMs]. */
    fun nextFrame(timeoutMs: Long): Frame?

    /** Turns the camera and torch off, for example to let the phone cool down. */
    fun pause()

    /** Turns them on again with the last settings, clearing [error]. Throws if the camera won't open. */
    fun resume()
}
