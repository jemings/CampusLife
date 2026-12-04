package campuslife.android.record

import campuslife.android.campus.Campus
import campuslife.android.data.CaptureOutbox
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.CloudPolicy
import campuslife.wire.LocalDay
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Timeline
import campuslife.wire.TimelineAnchor
import campuslife.wire.TimelineEvent
import campuslife.wire.TimelineEventType
import campuslife.wire.wireJson
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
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
 */
class Recordings(
    private val root: File,
    private val campus: Campus,
    private val captures: CaptureOutbox,
    private val recorder: () -> SegmentRecorder,
    private val clock: RecordingClock,
) {
    sealed interface State {
        data object Idle : State

        data class Recording(val captureId: String, val courseId: String, val paused: Boolean) : State
    }

    /** A recording whose process died, sealed from what it left; shown as recovered on this device only. */
    data class Recovered(val captureId: String, val courseId: String, val startedAt: Instant)

    private val states = MutableStateFlow<State>(State.Idle)
    private val recovering = MutableStateFlow(readRecovered())
    private var live: Live? = null

    val state: StateFlow<State> = states.asStateFlow()

    val recovered: StateFlow<List<Recovered>> = recovering.asStateFlow()

    private val failing = MutableStateFlow<List<String>>(emptyList())

    /** The Captures of recordings that could not be sealed, such as on a full disk; their folders stay to try again. */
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
        val captureId = captures.open(Origin(OriginType.RECORD), links = listOf(CaptureLink(CaptureLinkType.ABOUT, "item:$session")))
        val dir = File(root, captureId)
        val before = clock.monoNs()
        val wall = clock.wallMs()
        val journal = Journal(
            courseId = courseId,
            cloudPolicy = course.fields.defaultCloudPolicy ?: CloudPolicy.LOCAL_ONLY,
            bootId = clock.bootId(),
            startedAtMs = wall,
            anchors = listOf(TimelineAnchor(wall, before)),
            events = listOf(TimelineEvent(TimelineEventType.START, before, 0)),
        )
        val recording = Live(captureId, dir, journal, recorder(), runningSince = before)
        try {
            check(dir.mkdirs()) { "cannot make $dir" }
            recording.write()
            live = recording
            states.value = State.Recording(captureId, courseId, paused = false)
            recording.recorder.start(recording.nextFile(), recording::nextFile, recording)
            // MediaRecorder does not say when it began: the start lies between before and now.
            val took = clock.monoNs() - before
            recording.journal = recording.journal.copy(startUncertaintyMs = (took + NANOS_PER_MS - 1) / NANOS_PER_MS)
            recording.write()
        } catch (failure: Exception) {
            live = null
            states.value = State.Idle
            finish(captureId, dir, timeline = null)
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
        recording.write()
        states.value = State.Recording(recording.captureId, recording.journal.courseId, paused = true)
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
        recording.write()
        states.value = State.Recording(recording.captureId, recording.journal.courseId, paused = false)
    }

    /** A call began ([on]) or ended: the audio mode went to or left IN_CALL or IN_COMMUNICATION. */
    @Synchronized
    fun interrupted(on: Boolean) = span(TimelineEventType.INTERRUPTED, on)

    /** The system began ([on]) or stopped silencing this app's microphone. */
    @Synchronized
    fun silenced(on: Boolean) = span(TimelineEventType.SILENCED, on)

    @Synchronized
    fun stop() {
        val recording = live ?: return
        recording.recorder.stop()
        end(recording)
    }

    /**
     * Seals each recording a process that died left, from what it left: its segments, the one being written too, the
     * empty one dropped, and its timeline, which then has no stop (decision 13). One that left nothing is dropped.
     */
    @Synchronized
    fun recover() {
        val dead = root.listFiles { file -> file.isDirectory && file.name != live?.captureId }.orEmpty().sortedBy { it.name }
        for (dir in dead) {
            val journal = readJournal(dir)
            if (finish(dir.name, dir, journal?.timeline()) && journal != null) {
                remember(recovering.value + Recovered(dir.name, journal.courseId, Instant.ofEpochMilli(journal.startedAtMs)))
            }
        }
    }

    /** The user saw the recordings recovered. */
    @Synchronized
    fun dismissRecovered() = remember(emptyList())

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
            !on && open != null -> {
                open.ended = true
                recording.closeEnded(now)
            }
            else -> return
        }
        recording.write()
    }

    /** The recording ended, by the user or by the recorder: its stop, then its seal. */
    private fun end(recording: Live) {
        val now = clock.monoNs()
        recording.event(TimelineEventType.STOP, now)
        recording.journal = recording.journal.copy(anchors = recording.journal.anchors + TimelineAnchor(clock.wallMs(), now))
        recording.write()
        live = null
        states.value = State.Idle
        finish(recording.captureId, recording.dir, recording.journal.timeline())
    }

    /**
     * Adds the segments in [dir] the Capture does not hold yet, in order and numbered from 0, and seals it; drops a
     * Capture that has none, which the Hub would refuse. True when it was sealed here.
     */
    private fun finish(captureId: String, dir: File, timeline: Timeline?): Boolean {
        if (!captures.isOpen(captureId)) {
            dir.deleteRecursively()
            return false
        }
        val policy = readJournal(dir)?.cloudPolicy ?: CloudPolicy.LOCAL_ONLY
        val segments = dir.listFiles { file -> SEGMENT.matches(file.name) }.orEmpty().sortedBy { it.name }.filter { it.length() > 0 }
        val held = captures.fileCount(captureId)
        val sealed = if (segments.isEmpty() && held == 0) {
            captures.discard(captureId)
            false
        } else {
            segments.drop(held).forEachIndexed { index, file ->
                file.inputStream().use {
                    val seq = (held + index).toLong()
                    captures.addFile(captureId, it, CaptureOutbox.NewFile(AttachmentRole.AUDIO_SEGMENT, policy, declaredMime = AUDIO_MIME, seq = seq))
                }
            }
            captures.seal(captureId, timeline)
            true
        }
        dir.deleteRecursively()
        return sealed
    }

    private fun readJournal(dir: File): Journal? = try {
        Journal.read(File(dir, JOURNAL).readText())
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: NoSuchElementException) {
        null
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

    private fun remember(list: List<Recovered>) {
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
        replace(File(root, RECOVERED), JsonArray(rows).toString())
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

        fun write() = replace(File(dir, JOURNAL), journal.text())

        fun nextFile(): File = File(dir, String.format(Locale.ROOT, "seg-%05d.m4a", next++))

        override fun onSegmentOpened(file: File) = segment(TimelineEventType.SEGMENT_OPEN)

        override fun onSegmentClosed(file: File) = segment(TimelineEventType.SEGMENT_CLOSE)

        override fun onError(cause: Throwable) = synchronized(this@Recordings) {
            if (live === this) end(this)
        }

        private fun segment(type: TimelineEventType) = synchronized(this@Recordings) {
            if (live === this) {
                event(type, clock.monoNs())
                write()
            }
        }
    }

    private companion object {
        const val JOURNAL = "recording.json"
        const val RECOVERED = "recovered.json"
        const val CAPTURE_ID = "capture_id"
        const val COURSE_ID = "course_id"
        const val CLOUD_POLICY = "cloud_policy"
        const val STARTED_AT_MS = "started_at_ms"
        const val TIMELINE = "timeline"

        /** D15 (a): AAC in MPEG-4. */
        const val AUDIO_MIME = "audio/mp4"
        const val NANOS_PER_MS = 1_000_000L
        val SEGMENT = Regex("seg-\\d{5}\\.m4a")

        /** Writes [text] to [file] whole or not at all: a process that dies mid-write leaves the one before. */
        fun replace(file: File, text: String) {
            val partial = File(file.parentFile, "${file.name}.partial")
            partial.writeText(text)
            check(partial.renameTo(file)) { "cannot replace $file" }
        }
    }
}
