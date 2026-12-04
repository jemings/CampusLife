package campuslife.android.capture

import campuslife.android.campus.Campus
import campuslife.android.data.CaptureOutbox
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import java.io.InputStream
import java.time.Instant

/**
 * Photos taken in the app (D15). One taken while a recording goes on is a photo of the recording's Capture; any other
 * is a Capture of its own, sealed at once.
 */
class Photos(
    private val captures: CaptureOutbox,
    private val recordings: Recordings,
    private val campus: Campus,
    private val clock: RecordingClock,
) {
    /** The shutter: its monotonic time, its wall time, and the recording going on then, if any. */
    data class Shot(val monoNs: Long, val at: Instant, val during: Recordings.State.Recording?)

    fun shutter(): Shot = TODO("#3 PR8")

    /** Keeps the photo [source] gives, taken at [shot]; returns the Capture it went in. */
    fun keep(shot: Shot, source: () -> InputStream): String = TODO("#3 PR8")
}
