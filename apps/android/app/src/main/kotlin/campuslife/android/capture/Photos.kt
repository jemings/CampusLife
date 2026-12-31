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
import java.util.Locale

/** CameraX writes JPEG. */
internal const val PHOTO_MIME = "image/jpeg"

/**
 * Photos taken in the app (D15). One taken while a recording goes on is a photo of the recording's Capture; any other
 * is a camera Capture of its own, finished at once. Photos carry no seq, which orders audio segments alone.
 *
 * Each shot has a folder of its own in [folder], in which the camera writes its photo, and the photo is deleted there only once it
 * is stored. One that was not, as on a full disk or when the process died, is taken in by [recover]; the folder's name says when
 * it was taken and in which recording.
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

    /** The names of the shots of this process that are on their way, which [recover] leaves alone. Guarded by itself. */
    private val taking = HashSet<String>()

    /** Taken as the user presses the shutter: the time D15 asks of a photo is the shutter's. [keep] or [missed] ends it. */
    fun shutter(): Shot {
        val at = clock.wallMs()
        val id = Captures.newId()
        val during = recordings.state.value as? Recordings.State.Recording
        val shot = File(folder, "$at-$id" + during?.let { "-${it.captureId}-${it.cloudPolicy.name.lowercase(Locale.ROOT)}" }.orEmpty())
        synchronized(taking) { taking += shot.name }
        shot.mkdirs()
        return Shot(clock.monoNs(), Instant.ofEpochMilli(at), during, id, File(shot, PHOTO))
    }

    /** The camera said it wrote no photo for [shot]. Whether it left one in the folder all the same, which [recover] then takes in. */
    fun missed(shot: Shot): Boolean = try {
        val left = shot.file.parentFile!!
        (pictureIn(left) != null).also { left.delete() }
    } finally {
        ended(shot)
    }

    /** Keeps the photo written for [shot] as [store] does, and then deletes its file; returns the Capture it went in. */
    fun keep(shot: Shot): String = try {
        store(shot).also {
            shot.file.delete()
            shot.file.parentFile!!.delete()
        }
    } finally {
        ended(shot)
    }

    private fun ended(shot: Shot) = synchronized(taking) { taking -= shot.file.parentFile!!.name }

    /**
     * Makes each photo that was written and never stored a Capture of its own. One taken in a recording has the policy of it and
     * is linked to what that is of, as [store] has it; any other is local only (D8). One whose recording took it as the process
     * died comes a second time. A folder whose name is not a shot's stays as it is, and so does a photo that cannot be stored
     * now: it holds up no other, and why is thrown once all were tried.
     */
    fun recover() {
        val failures = folder.listFiles().orEmpty().sortedBy { it.name }.mapNotNull { left ->
            val (at, id, during, policy) = SHOT.matchEntire(left.name)?.destructured ?: return@mapNotNull null
            if (synchronized(taking) { left.name in taking }) return@mapNotNull null
            runCatching {
                pictureIn(left)?.let { photo ->
                    recover(photo, Instant.ofEpochMilli(at.toLong()), id, during.ifEmpty { null }, policy)
                    photo.delete()
                }
                left.delete()
            }.exceptionOrNull()
        }
        failures.firstOrNull()?.let { first -> throw first.also { failures.drop(1).forEach(it::addSuppressed) } }
    }

    /**
     * The photo in the folder [shot]. CameraX writes one under a name of its own and then renames it, so it may stand there under
     * that name if the process died or the disk filled; it is one if it is whole. What was surely cut short is deleted.
     */
    private fun pictureIn(shot: File): File? {
        val named = File(shot, PHOTO)
        val unnamed = shot.listFiles { file -> file.name.startsWith(CAMERAX) }.orEmpty().associateWith(::jpegOf)
        for ((file, holds) in unnamed) if (holds == Jpeg.CUT) file.delete()
        return named.takeIf { it.exists() } ?: unnamed.entries.firstOrNull { it.value == Jpeg.WHOLE }?.key
    }

    private fun recover(file: File, taken: Instant, id: String, during: String?, policy: String) {
        val photo = Captures.NewFile(
            AttachmentRole.PHOTO,
            if (during == null) CloudPolicy.LOCAL_ONLY else CloudPolicy.entries.find { it.name.lowercase(Locale.ROOT) == policy } ?: CloudPolicy.BLOCKED,
            declaredMime = PHOTO_MIME,
            capturedAt = taken,
            capturedAtPrecision = CapturedAtPrecision.EXACT,
        )
        val links = during?.let(captures::links).orEmpty()
        captures.capture(Origin(OriginType.CAMERA), listOf(Captures.Incoming(file::inputStream, photo)), links = links, id = id, createdAt = taken)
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
        const val PHOTO = "photo.jpg"
        const val CAMERAX = "CameraX"
        const val UUID = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"

        /** When it was taken, in epoch milliseconds, the id of the Capture it may become, and its recording and that one's policy. */
        val SHOT = Regex("([0-9]{1,15})-($UUID)(?:-($UUID)-([a-z_]+))?")
    }
}
