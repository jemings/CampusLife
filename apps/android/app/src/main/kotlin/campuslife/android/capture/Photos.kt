package campuslife.android.capture

import campuslife.android.data.Captures
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.wire.AttachmentRole
import campuslife.wire.CapturedAtPrecision
import campuslife.wire.CloudPolicy
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Instant

/** CameraX writes JPEG. */
internal const val PHOTO_MIME = "image/jpeg"

/**
 * Photos taken in the app (D15). One taken while a recording goes on is a photo of the recording's Capture; any other
 * is a camera Capture of its own, finished at once. Photos carry no seq, which orders audio segments alone.
 *
 * The camera writes a photo into [folder], and it is deleted there only once it is stored. One that was not, as on a full disk or
 * when the process died, is taken in by [recover].
 */
class Photos(
    private val captures: Captures,
    private val recordings: Recordings,
    private val clock: RecordingClock,
    private val folder: File,
) {
    /**
     * The shutter: its monotonic time, its wall time, and the recording going on then, if any. The photo is written to
     * [file]; [id] is that of its Capture, when it is one of its own.
     */
    class Shot internal constructor(val monoNs: Long, val at: Instant, val during: Recordings.State.Recording?, internal val id: String, val file: File)

    /** The names of the photos of this process that are on their way, which [recover] leaves alone. Guarded by itself. */
    private val taking = HashSet<String>()

    /** Taken as the user presses the shutter: the time D15 asks of a photo is the shutter's. [keep] or [missed] ends it. */
    fun shutter(): Shot {
        folder.mkdirs()
        val at = clock.wallMs()
        val id = Captures.newId()
        val file = File(folder, "$at-$id.jpg")
        synchronized(taking) { taking += file.name }
        return Shot(clock.monoNs(), Instant.ofEpochMilli(at), recordings.state.value as? Recordings.State.Recording, id, file)
    }

    /** The camera wrote no photo for [shot]. */
    fun missed(shot: Shot) {
        synchronized(taking) { taking -= shot.file.name }
    }

    /** Keeps the photo written for [shot] as [store] does, and then deletes its file; returns the Capture it went in. */
    fun keep(shot: Shot): String = try {
        store(shot).also { shot.file.delete() }
    } finally {
        missed(shot)
    }

    /**
     * Makes each photo that was written and never stored a Capture of its own, local only, as no recording is known of it (D8).
     * One whose recording took it as the process died comes a second time. A file whose name is not a photo's stays as it is,
     * and so does a photo that cannot be stored now: it holds up no other, and why is thrown once all were tried.
     */
    fun recover() {
        val failures = folder.listFiles().orEmpty().sortedBy { it.name }.mapNotNull { file ->
            val (at, id) = NAME.matchEntire(file.name)?.destructured ?: return@mapNotNull null
            if (synchronized(taking) { file.name in taking }) return@mapNotNull null
            runCatching { recover(file, Instant.ofEpochMilli(at.toLong()), id) }.exceptionOrNull()
        }
        failures.firstOrNull()?.let { first -> throw first.also { failures.drop(1).forEach(it::addSuppressed) } }
    }

    private fun recover(file: File, taken: Instant, id: String) {
        val photo = Captures.NewFile(
            AttachmentRole.PHOTO,
            CloudPolicy.LOCAL_ONLY,
            declaredMime = PHOTO_MIME,
            capturedAt = taken,
            capturedAtPrecision = CapturedAtPrecision.EXACT,
        )
        captures.capture(Origin(OriginType.CAMERA), listOf(Captures.Incoming(file::inputStream, photo)), id = id, createdAt = taken)
        file.delete()
    }

    /**
     * Stores the photo written for [shot]; returns the Capture it went in. A photo whose recording ended as
     * it was taken is a Capture of its own, linked to the recording's session and of the recording's policy, whatever
     * became of its course meanwhile (D7, D8); any other photo with no recording is local only (D8: no course).
     */
    private fun store(shot: Shot): String {
        val during = shot.during
        if (during != null && recordings.photo(during.captureId, shot.file::inputStream, shot.monoNs, shot.at)) return during.captureId
        val links = during?.let { captures.links(it.captureId) }.orEmpty()
        val policy = during?.cloudPolicy ?: CloudPolicy.LOCAL_ONLY
        val photo = Captures.NewFile(
            AttachmentRole.PHOTO,
            policy,
            declaredMime = PHOTO_MIME,
            capturedAt = shot.at,
            capturedAtPrecision = CapturedAtPrecision.EXACT,
            capturedMonoNs = shot.monoNs,
        )
        return captures.capture(Origin(OriginType.CAMERA), listOf(Captures.Incoming(shot.file::inputStream, photo)), links = links, id = shot.id)
    }

    private companion object {
        /** When it was taken, in epoch milliseconds, and the id of the Capture it may become. */
        val NAME = Regex("([0-9]{1,15})-([0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})\\.jpg")
    }
}
