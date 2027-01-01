package campuslife.android.record

import campuslife.android.campus.Campus
import campuslife.android.capture.PHOTO_MIME
import campuslife.android.data.BlobFiles
import campuslife.android.data.Captures
import campuslife.android.data.Captures.Seal
import campuslife.android.data.syncDirectory
import campuslife.android.data.writeWhole
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.CapturedAtPrecision
import campuslife.wire.CloudPolicy
import campuslife.wire.LocalDay
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Timeline
import campuslife.wire.TimelineAnchor
import campuslife.wire.TimelineEvent
import campuslife.wire.TimelineEventType
import campuslife.wire.isUuid
import campuslife.wire.wireJson
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * The recordings of this device (decision 13): it owns each recording's timeline and Capture, and keeps both in
 * [root] as it goes, so a recording whose process died is sealed from what it left (D7).
 *
 * A recording is the folder `<root>/<capture id>`: its segment files, numbered in recording order, and its journal,
 * the timeline so far. The segments become audio_segment files of the Capture only as it is sealed, until #53 finds
 * whether MediaRecorder has finished a file when it reports the next one started.
 *
 * A folder that holds sound and whose Capture is gone, as with a corrupt database the platform made anew, is the only
 * copy of its recording: it is revived as a new Capture, whose id is kept in the folder until the folder goes (#215).
 *
 * The timeline's media position 0 is the first segment's start. MediaRecorder does not say when that was: it lies
 * between START, taken as the recorder is asked to start, and the first segment_open, and start_uncertainty_ms covers
 * that time.
 */
class Recordings(
    private val root: File,
    private val campus: Campus,
    private val captures: Captures,
    private val recorder: () -> SegmentRecorder,
    private val clock: RecordingClock,
) {
    sealed interface State {
        data object Idle : State

        /** [cloudPolicy] is the recording's own, fixed as it started (D8), whatever becomes of its course. */
        data class Recording(val captureId: String, val courseId: String, val paused: Boolean, val cloudPolicy: CloudPolicy) : State
    }

    /** A recording whose process died, sealed from what it left; shown as recovered on this device only. */
    data class Recovered(val captureId: String, val courseId: String, val startedAt: Instant)

    private val states = MutableStateFlow<State>(State.Idle)
    private val recovering = MutableStateFlow(readRecovered())
    private var live: Live? = null

    /** A call, and the system silencing the microphone, as last told: they go on through a pause and before a start. */
    private var calling = false
    private var silencing = false

    /** Guards the recovered list alone, so seeing it never waits for a seal going on under the lock of this. */
    private val recoveredLock = Any()

    val state: StateFlow<State> = states.asStateFlow()

    val recovered: StateFlow<List<Recovered>> = recovering.asStateFlow()

    private val failing = MutableStateFlow<List<String>>(emptyList())

    /**
     * The Captures of recordings that could not be sealed, such as on a full disk or as their journal failed to be read;
     * their folders stay to try again.
     */
    val unsealed: StateFlow<List<String>> = failing.asStateFlow()

    /**
     * Starts recording [courseId]: its lecture session today in the display zone is found or made first (decision 6,
     * D10), and the Capture links only that (decision 11). Returns the Capture id.
     */
    @Synchronized
    fun start(courseId: String): String {
        check(live == null) { "a recording is going on" }
        val course = requireNotNull(campus.course(courseId)) { "course $courseId is not shown" }
        val today = Instant.ofEpochMilli(clock.wallMs()).atZone(ZoneId.of(Campus.DISPLAY_ZONE)).toLocalDate()
        val session = campus.sessionFor(courseId, LocalDay(today, Campus.DISPLAY_ZONE))
        // A process that dies between the Capture and its folder leaves a recording Capture with no folder: recover
        // finds those by the Capture, under this root.
        check(root.isDirectory || root.mkdirs()) { "cannot make $root" }
        val captureId = captures.open(Origin(OriginType.RECORD), links = listOf(CaptureLink(CaptureLinkType.ABOUT, "item:$session")))
        val dir = File(root, captureId)
        val before = clock.monoNs()
        val wall = clock.wallMs()
        val held = listOf(TimelineEventType.INTERRUPTED to calling, TimelineEventType.SILENCED to silencing).filter { it.second }.map { it.first }
        val journal = Journal(
            courseId = courseId,
            cloudPolicy = course.fields.defaultCloudPolicy ?: CloudPolicy.LOCAL_ONLY,
            bootId = clock.bootId(),
            startedAtMs = wall,
            anchors = listOf(TimelineAnchor(wall, before)),
            events = listOf(TimelineEvent(TimelineEventType.START, before, 0)) + held.map { TimelineEvent(it, before, 0) },
        )
        val recording = Live(captureId, dir, journal, recorder(), runningSince = before)
        recording.spans += held.map(::Span)
        var running = false
        try {
            check(dir.mkdirs()) { "cannot make $dir" }
            recording.write()
            live = recording
            states.value = State.Recording(captureId, courseId, paused = false, journal.cloudPolicy)
            running = true
            recording.recorder.start(recording.nextFile(), recording::nextFile, recording)
            // A journal that could not be written as the first segment opened has ended the recording already.
            if (live !== recording) throw IOException("the journal of $captureId could not be written as it started")
            // MediaRecorder does not say when it began: the start lies between before and now.
            val took = clock.monoNs() - before
            recording.journal = recording.journal.copy(startUncertaintyMs = (took + NANOS_PER_MS - 1) / NANOS_PER_MS)
            recording.write()
        } catch (failure: Exception) {
            val ending = live === recording
            live = null
            states.value = State.Idle
            // A recorder that runs with no recording to keep would hold the microphone with no notification.
            if (running && ending) {
                try {
                    recording.recorder.stop()
                } catch (_: Exception) {
                    // The failure to report is the one that ended the start.
                }
            }
            finish(captureId, dir) { recording.journal }
            throw failure
        }
        return captureId
    }

    @Synchronized
    fun pause() {
        val recording = live ?: return
        if (recording.paused) return
        recording.recorder.pause()
        val now = clock.monoNs()
        recording.event(TimelineEventType.PAUSE, now)
        recording.mediaMs = recording.mediaAt(now)
        recording.runningSince = null
        recording.spans += Span(TimelineEventType.PAUSE)
        if (!keep(recording)) return
        states.value = State.Recording(recording.captureId, recording.journal.courseId, paused = true, recording.journal.cloudPolicy)
    }

    @Synchronized
    fun resume() {
        val recording = live ?: return
        if (!recording.paused) return
        recording.recorder.resume()
        val now = clock.monoNs()
        recording.runningSince = now
        recording.spans.removeAt(recording.spans.lastIndex)
        recording.event(TimelineEventType.RESUME, now)
        recording.closeEnded(now)
        // A call or a silenced microphone that began while paused and goes on is recorded from here.
        recording.reopen(TimelineEventType.INTERRUPTED, calling, now)
        recording.reopen(TimelineEventType.SILENCED, silencing, now)
        if (!keep(recording)) return
        states.value = State.Recording(recording.captureId, recording.journal.courseId, paused = false, recording.journal.cloudPolicy)
    }

    /**
     * Adds the photo [source] gives to the recording's Capture [captureId] if it is the one going on, as a photo of the
     * recording's policy taken at [monoNs] and [at] (D15). False, with [source] not opened, when that recording is not
     * going on, as when it ended as the photo was taken.
     */
    @Synchronized
    fun photo(captureId: String, source: () -> InputStream, monoNs: Long, at: Instant): Boolean {
        val recording = live?.takeIf { it.captureId == captureId } ?: return false
        val photo = Captures.NewFile(
            AttachmentRole.PHOTO,
            recording.journal.cloudPolicy,
            declaredMime = PHOTO_MIME,
            capturedAt = at,
            capturedAtPrecision = CapturedAtPrecision.EXACT,
            capturedMonoNs = monoNs,
        )
        source().use { captures.addFile(captureId, it, photo) }
        return true
    }

    /** A call began ([on]) or ended: the audio mode went to or left IN_CALL or IN_COMMUNICATION. */
    @Synchronized
    fun interrupted(on: Boolean) {
        calling = on
        span(TimelineEventType.INTERRUPTED, on)
    }

    /** The system began ([on]) or stopped silencing this app's microphone. */
    @Synchronized
    fun silenced(on: Boolean) {
        silencing = on
        span(TimelineEventType.SILENCED, on)
    }

    @Synchronized
    fun stop() {
        val recording = live ?: return
        recording.recorder.stop()
        // A journal that could not be written as the last segment closed has ended it already.
        if (live === recording) end(recording)
    }

    /**
     * Seals each recording a process that died left, from what it left: its segments, the one being written too, the
     * empty one dropped, and its timeline, which then has no stop (decision 13). One that left nothing is dropped, and
     * so is a recording Capture whose process died before it made the folder. One whose Capture is gone is sealed in a
     * new one (#215). A recording that cannot be sealed keeps its folder for the next time and is named in [unsealed].
     */
    @Synchronized
    fun recover() {
        if (!root.isDirectory) return
        val folders = root.listFiles { file -> file.isDirectory }.orEmpty().map { it.name }
        val dead = (folders + captures.openIds(OriginType.RECORD)).toSortedSet() - setOfNotNull(live?.captureId)
        for (captureId in dead) {
            val dir = File(root, captureId)
            val sealed = finish(captureId, dir) { readJournal(dir) } ?: continue
            val journal = sealed.journal ?: continue
            remember { it + Recovered(sealed.captureId, journal.courseId, journal.startedAt) }
        }
    }

    /**
     * Deletes what is left here of the sound [sha256s], which is stored and is to be deleted for good: [recover] would revive it from a
     * folder whose Capture is gone. The folders of the Captures [captureIds] go whole: each could not be deleted as its recording was
     * sealed, or as the one revived from it was. A recording not stored yet keeps what it has. What cannot be deleted throws.
     */
    @Synchronized
    fun forget(captureIds: Set<String>, sha256s: Set<String>) {
        for (dir in root.listFiles { file -> file.isDirectory }.orEmpty()) {
            val pair = File(dir, REVIVED_AS)
            val of = if (captures.sealOf(dir.name) == null && pair.isFile) pair.readText() else dir.name
            val seal = captures.sealOf(of)
            if (seal == Seal.OPEN) continue
            if (seal == null || of !in captureIds) {
                val going = segmentFiles(dir).filter { BlobFiles.sha256Of(it) in sha256s }
                for (segment in going) Files.delete(segment.toPath())
                if (going.isEmpty() || soundFiles(dir).isNotEmpty()) continue
            }
            delete(dir)
            if (dir.exists()) throw IOException("the folder ${dir.name} of a recording to be deleted is there still")
        }
    }

    /** The user saw the recordings recovered; it does not wait for a seal going on. */
    fun dismissRecovered() = remember { emptyList() }

    /** A call or a silenced microphone: a span while recording, closed by a resume when it ends (E15). */
    private fun span(type: TimelineEventType, on: Boolean) {
        val recording = live ?: return
        val open = recording.spans.lastOrNull { it.type == type && !it.ended }
        val now = clock.monoNs()
        when {
            // Nothing is recorded while paused, so nothing is interrupted.
            on && open == null && !recording.paused -> {
                recording.spans += Span(type)
                recording.event(type, now)
            }
            // While paused the pause is on top: the span closes as the pause does.
            !on && open != null -> {
                open.ended = true
                recording.closeEnded(now)
            }
            else -> return
        }
        keep(recording)
    }

    /**
     * Writes the journal of [recording]; one that cannot be written, as on a full disk, ends the recording, since the
     * next segment could not be written either. False when it ended.
     */
    private fun keep(recording: Live): Boolean = try {
        recording.write()
        true
    } catch (failure: Exception) {
        Log.w(TAG, "the journal of recording ${recording.captureId} cannot be written; it ends", failure)
        if (live === recording) {
            // The recorder's own reports from here are not this recording's.
            live = null
            try {
                recording.recorder.stop()
            } catch (_: Exception) {
                // The recorder is stopping anyway; the failure to report is the journal's.
            }
            end(recording)
        }
        false
    }

    /**
     * The recording ended, by the user, by the recorder or by a journal that cannot be written: its stop, then its
     * seal from the timeline it has, whether or not that reached the journal.
     */
    private fun end(recording: Live) {
        val now = clock.monoNs()
        recording.event(TimelineEventType.STOP, now)
        recording.journal = recording.journal.copy(anchors = recording.journal.anchors + TimelineAnchor(clock.wallMs(), now))
        try {
            recording.write()
        } catch (failure: Exception) {
            Log.w(TAG, "the journal of recording ${recording.captureId} cannot be written as it stops", failure)
        }
        live = null
        states.value = State.Idle
        // The system silences a recording, not the microphone: the next recording starts unsilenced (calls are read
        // again as it starts).
        silencing = false
        finish(recording.captureId, recording.dir) { recording.journal }
    }

    /** A Capture sealed here, and the [journal] it was sealed from, null when that was absent or damaged. */
    private class Sealed(val captureId: String, val journal: Journal?)

    /**
     * Seals the recording in [dir], started as [captureId], and deletes [dir]. Returns the Capture sealed here, or null
     * when none was. One that fails, as on a full disk, keeps [dir] for the next [recover] and is named in [unsealed];
     * the failure goes no further. [journal] is asked once, and only when there is something to seal: a folder that is
     * only to be deleted goes whether or not its journal can be read.
     */
    private fun finish(captureId: String, dir: File, journal: () -> Journal?): Sealed? = try {
        seal(captureId, dir, journal).also { failing.value -= captureId }
    } catch (failure: Exception) {
        Log.w(TAG, "recording $captureId is not sealed yet", failure)
        if (captureId !in failing.value) failing.value += captureId
        null
    }

    private fun seal(captureId: String, dir: File, journal: () -> Journal?): Sealed? {
        val sealed = when (captures.sealOf(captureId)) {
            Seal.OPEN -> sealOpen(captureId, dir, journal)
            Seal.SEALED -> null
            null -> revive(dir, journal)
        }
        delete(dir)
        return sealed
    }

    /**
     * Adds the segments in [dir] the open Capture does not hold yet, in order and numbered from 0, and seals it; drops a
     * Capture that has none, which the owner would refuse.
     */
    private fun sealOpen(captureId: String, dir: File, journal: () -> Journal?): Sealed? {
        val sound = soundFiles(dir)
        if (sound.isEmpty() && captures.fileCount(captureId) == 0) {
            captures.discard(captureId)
            return null
        }
        val kept = journal()
        // A partial seal goes on from the segments added; the Capture may hold photos too (D15).
        val held = captures.nextSeq(captureId, AttachmentRole.AUDIO_SEGMENT)
        for (segment in segments(sound, kept).drop(held.toInt())) {
            segment.open().use { captures.addFile(captureId, it, segment.file) }
        }
        captures.seal(captureId, kept?.timeline())
        return Sealed(captureId, kept)
    }

    /**
     * Seals the sound in [dir], whose Capture is gone, in the new Capture [dir] is paired with; one that is there already
     * is the work of a revival cut before [dir] was deleted. It links no lecture session: the session's create may be
     * gone too, and the owner refuses a link to an Item it does not have. Its note tells the user which recording it is,
     * and it was made when the recording started, as any recording's Capture is, if the journal says when.
     */
    private fun revive(dir: File, journal: () -> Journal?): Sealed? {
        val sound = soundFiles(dir)
        if (sound.isEmpty()) return null
        val captureId = revivedAs(dir)
        if (captures.sealOf(captureId) != null) return null
        val kept = journal()
        Log.w(TAG, "recording ${dir.name} has no capture; it is revived as $captureId")
        captures.capture(
            Origin(OriginType.RECORD),
            segments(sound, kept),
            userNote = revivedNote(kept?.startedAt),
            timeline = kept?.timeline(),
            id = captureId,
            createdAt = kept?.startedAt,
        )
        return Sealed(captureId, kept)
    }

    private fun revivedNote(startedAt: Instant?): String =
        if (startedAt == null) REVIVED_START_UNKNOWN
        else "$REVIVED, ${startedAt.atZone(ZoneId.of(Campus.DISPLAY_ZONE)).format(REVIVED_START)} 시작"

    /**
     * The id of the Capture that revives the recording in [dir], the same each time: it is on disk before it is used. A
     * file that holds no id, as one a failing disk tore, gets a new one.
     */
    private fun revivedAs(dir: File): String {
        val pair = File(dir, REVIVED_AS)
        val paired = try {
            String(Files.readAllBytes(pair.toPath()), Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            null
        }
        return paired?.takeIf(::isUuid) ?: Captures.newId().also { writeWhole(pair, it) }
    }

    /** The segment files in [dir] that hold sound, in order. */
    private fun soundFiles(dir: File): List<File> = segmentFiles(dir).sortedBy { it.name }.filter { Files.size(it.toPath()) > 0 }

    /**
     * The segments of [sound], numbered from 0. Without a [journal] the course's policy is unknown: they get the most
     * restrictive one, which the user can lift later.
     */
    private fun segments(sound: List<File>, journal: Journal?): List<Captures.Incoming> {
        val policy = journal?.cloudPolicy ?: CloudPolicy.BLOCKED
        return sound.mapIndexed { index, file ->
            val segment = Captures.NewFile(AttachmentRole.AUDIO_SEGMENT, policy, declaredMime = AUDIO_MIME, seq = index.toLong())
            Captures.Incoming({ file.inputStream() }, segment)
        }
    }

    /**
     * The segment files in [dir], none when there is no [dir]; one that cannot be reached or listed whole throws, as it
     * may hold sound.
     */
    private fun segmentFiles(dir: File): List<File> = try {
        Files.newDirectoryStream(dir.toPath()).use { files -> files.map { it.toFile() }.filter { SEGMENT.matches(it.name) } }
    } catch (_: NoSuchFileException) {
        emptyList()
    } catch (failure: DirectoryIteratorException) {
        throw IOException("cannot list $dir", failure)
    }

    /**
     * Deletes [dir], its segments first and on disk: while one is left, so is the Capture they were revived as, or the
     * next [recover] would revive what is left as another. What cannot be deleted stays for the next [recover].
     */
    private fun delete(dir: File) {
        try {
            val segments = segmentFiles(dir)
            for (segment in segments) Files.delete(segment.toPath())
            if (segments.isNotEmpty()) syncDirectory(dir)
        } catch (failure: IOException) {
            Log.w(TAG, "the folder ${dir.name} of a recording that is done was not deleted", failure)
            return
        }
        dir.deleteRecursively()
    }

    /**
     * The journal in [dir], or null when there is none to go by, now or later: it is absent or damaged. One that is there
     * and fails to be read throws, as the next read may give it.
     */
    private fun readJournal(dir: File): Journal? {
        // Not File.readText, which reports a file that cannot be opened as one that is not there.
        val bytes = try {
            Files.readAllBytes(File(dir, JOURNAL).toPath())
        } catch (_: NoSuchFileException) {
            return null
        }
        return try {
            Journal.read(String(bytes, Charsets.UTF_8))
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: NoSuchElementException) {
            null
        }
    }

    private fun readRecovered(): List<Recovered> = try {
        wireJson.parseToJsonElement(File(root, RECOVERED).readText()).jsonArray.map {
            val row = it.jsonObject
            Recovered(
                row.getValue(CAPTURE_ID).jsonPrimitive.content,
                row.getValue(COURSE_ID).jsonPrimitive.content,
                Instant.ofEpochMilli(row.getValue(STARTED_AT_MS).jsonPrimitive.long),
            )
        }
    } catch (_: IOException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    } catch (_: NoSuchElementException) {
        emptyList()
    }

    private fun remember(change: (List<Recovered>) -> List<Recovered>) = synchronized(recoveredLock) {
        val list = change(recovering.value)
        root.mkdirs()
        val rows = list.map {
            JsonObject(
                mapOf(
                    CAPTURE_ID to JsonPrimitive(it.captureId),
                    COURSE_ID to JsonPrimitive(it.courseId),
                    STARTED_AT_MS to JsonPrimitive(it.startedAt.toEpochMilli()),
                ),
            )
        }
        try {
            writeWhole(File(root, RECOVERED), JsonArray(rows).toString())
        } catch (failure: Exception) {
            // As on a full disk: the list is shown for now, and the recordings it names are sealed either way.
            Log.w(TAG, "the recovered recordings cannot be kept on disk", failure)
        }
        recovering.value = list
    }

    /** What a recording keeps as it goes: enough to seal it if its process dies. Its timeline is the wire's. */
    private data class Journal(
        val courseId: String,
        val cloudPolicy: CloudPolicy,
        val bootId: String,
        val startedAtMs: Long,
        val startUncertaintyMs: Long? = null,
        val anchors: List<TimelineAnchor>,
        val events: List<TimelineEvent>,
    ) {
        val startedAt: Instant get() = Instant.ofEpochMilli(startedAtMs)

        fun timeline() = Timeline(bootId, anchors, startUncertaintyMs, events)

        fun text(): String = JsonObject(
            mapOf(
                COURSE_ID to JsonPrimitive(courseId),
                CLOUD_POLICY to JsonPrimitive(cloudPolicy.name),
                STARTED_AT_MS to JsonPrimitive(startedAtMs),
                TIMELINE to wireJson.encodeToJsonElement(Timeline.serializer(), timeline()),
            ),
        ).toString()

        companion object {
            fun read(text: String): Journal {
                val row = wireJson.parseToJsonElement(text).jsonObject
                val timeline = wireJson.decodeFromJsonElement(Timeline.serializer(), row.getValue(TIMELINE))
                return Journal(
                    courseId = row.getValue(COURSE_ID).jsonPrimitive.content,
                    cloudPolicy = CloudPolicy.valueOf(row.getValue(CLOUD_POLICY).jsonPrimitive.content),
                    bootId = timeline.bootId,
                    startedAtMs = row.getValue(STARTED_AT_MS).jsonPrimitive.long,
                    startUncertaintyMs = timeline.startUncertaintyMs,
                    anchors = timeline.anchors,
                    events = timeline.events,
                )
            }
        }
    }

    /** A pause, call or silenced microphone a resume has not closed; [ended] when it ended under another span. */
    private class Span(val type: TimelineEventType, var ended: Boolean = false)

    /** The recording going on in this process; it changes only under the lock of [Recordings]. */
    private inner class Live(
        val captureId: String,
        val dir: File,
        var journal: Journal,
        val recorder: SegmentRecorder,
        /** The monotonic time media has run from; null while paused. */
        var runningSince: Long?,
    ) : SegmentRecorder.Listener {
        /** Media time before [runningSince]. */
        var mediaMs = 0L
        val spans = mutableListOf<Span>()
        private var next = 0

        val paused: Boolean get() = runningSince == null

        /** Whether the first segment has opened: media position 0 is its start. */
        private var opened = false

        fun mediaAt(now: Long): Long = mediaMs + (runningSince?.let { (now - it) / NANOS_PER_MS } ?: 0)

        fun event(type: TimelineEventType, now: Long) {
            journal = journal.copy(events = journal.events + TimelineEvent(type, now, mediaAt(now)))
        }

        /** A resume for each span on top that has ended: each resume closes the most recent span (E15). */
        fun closeEnded(now: Long) {
            while (spans.lastOrNull()?.ended == true) {
                spans.removeAt(spans.lastIndex)
                event(TimelineEventType.RESUME, now)
            }
        }

        /** A span for a call or a silenced microphone still [on] that no span stands for. */
        fun reopen(type: TimelineEventType, on: Boolean, now: Long) {
            if (on && spans.none { it.type == type && !it.ended }) {
                spans += Span(type)
                event(type, now)
            }
        }

        fun write() = writeWhole(File(dir, JOURNAL), journal.text())

        fun nextFile(): File = File(dir, String.format(Locale.ROOT, "seg-%05d.m4a", next++))

        override fun onSegmentOpened(file: File) = segment(TimelineEventType.SEGMENT_OPEN)

        override fun onSegmentClosed(file: File) = segment(TimelineEventType.SEGMENT_CLOSE)

        override fun onError(cause: Throwable) = synchronized(this@Recordings) {
            if (live === this) end(this)
        }

        private fun segment(type: TimelineEventType) = synchronized(this@Recordings) {
            if (live === this) {
                val now = clock.monoNs()
                if (type == TimelineEventType.SEGMENT_OPEN && !opened) {
                    opened = true
                    if (!paused) runningSince = now
                }
                event(type, now)
                keep(this)
            }
        }
    }

    private companion object {
        const val TAG = "Recordings"
        const val JOURNAL = "recording.json"
        const val RECOVERED = "recovered.json"

        /** In a recording's folder: the id of the Capture that revives it (#215). */
        const val REVIVED_AS = "revived-as"
        const val REVIVED = "되살린 녹음"
        const val REVIVED_START_UNKNOWN = "$REVIVED, 시작 시각을 알 수 없음"
        val REVIVED_START: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        const val CAPTURE_ID = "capture_id"
        const val COURSE_ID = "course_id"
        const val CLOUD_POLICY = "cloud_policy"
        const val STARTED_AT_MS = "started_at_ms"
        const val TIMELINE = "timeline"

        /** D15 (a): AAC in MPEG-4. */
        const val AUDIO_MIME = "audio/mp4"
        const val NANOS_PER_MS = 1_000_000L
        val SEGMENT = Regex("seg-\\d{5}\\.m4a")
    }
}
