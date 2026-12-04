package campuslife.android.capture

import campuslife.android.campus.Campus
import campuslife.android.data.CaptureOutbox
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.wire.AttachmentRole
import campuslife.wire.CapturedAtPrecision
import campuslife.wire.CloudPolicy
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.InputStream
import java.time.Instant

/** CameraX writes JPEG. */
internal const val PHOTO_MIME = "image/jpeg"

/**
 * Photos taken in the app (D15). One taken while a recording goes on is a photo of the recording's Capture; any other
 * is a camera Capture of its own, sealed at once. Photos carry no seq, which orders audio segments alone.
 */
class Photos(
    private val captures: CaptureOutbox,
    private val recordings: Recordings,
    private val campus: Campus,
    private val clock: RecordingClock,
) {
    /** The shutter: its monotonic time, its wall time, and the recording going on then, if any. */
    data class Shot(val monoNs: Long, val at: Instant, val during: Recordings.State.Recording?)

    /** Taken as the user presses the shutter: the time D15 asks of a photo is the shutter's. */
    fun shutter(): Shot = Shot(clock.monoNs(), Instant.ofEpochMilli(clock.wallMs()), recordings.state.value as? Recordings.State.Recording)

    /**
     * Keeps the photo [source] gives, taken at [shot]; returns the Capture it went in. A photo whose recording ended as
     * it was taken is a Capture of its own, linked to the recording's session and of its course's policy (D7, D8); any
     * other photo with no recording is local only (D8: no course).
     */
    fun keep(shot: Shot, source: () -> InputStream): String {
        val during = shot.during
        if (during != null && recordings.photo(during.captureId, source, shot.monoNs, shot.at)) return during.captureId
        val links = during?.let { captures.links(it.captureId) }.orEmpty()
        val policy = during?.let { campus.course(it.courseId)?.fields?.defaultCloudPolicy } ?: CloudPolicy.LOCAL_ONLY
        val photo = CaptureOutbox.NewFile(
            AttachmentRole.PHOTO,
            policy,
            declaredMime = PHOTO_MIME,
            capturedAt = shot.at,
            capturedAtPrecision = CapturedAtPrecision.EXACT,
            capturedMonoNs = shot.monoNs,
        )
        return captures.capture(Origin(OriginType.CAMERA), listOf(CaptureOutbox.Incoming(source, photo)), links = links)
    }
}
