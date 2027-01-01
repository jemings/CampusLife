package campuslife.android.record

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.campus.Campus
import campuslife.android.capture.Photos
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Captures
import campuslife.android.data.Captures.Seal
import campuslife.android.data.UserData
import campuslife.android.data.commits
import campuslife.android.data.listed
import campuslife.android.data.memoryDatabase
import campuslife.android.data.ownerOf
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureCommit
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.CapturedAtPrecision
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.ItemKind
import campuslife.wire.LectureSessionFields
import campuslife.wire.LocalDay
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Timeline
import campuslife.wire.TimelineAnchor
import campuslife.wire.TimelineEvent
import campuslife.wire.TimelineEventType
import campuslife.wire.TimelineEventType.INTERRUPTED
import campuslife.wire.TimelineEventType.PAUSE
import campuslife.wire.TimelineEventType.RESUME
import campuslife.wire.TimelineEventType.SEGMENT_CLOSE
import campuslife.wire.TimelineEventType.SEGMENT_OPEN
import campuslife.wire.TimelineEventType.SILENCED
import campuslife.wire.TimelineEventType.START
import campuslife.wire.TimelineEventType.STOP
import campuslife.wire.wireJson
import java.io.File
import java.io.IOException
import java.nio.file.StandardWatchEventKinds
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** A recording over a fake recorder (decision 13): its session, its Capture, its timeline, and what a dead one leaves. */
@RunWith(AndroidJUnit4::class)
class RecordingsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clock = FakeClock()
    private lateinit var root: File
    private lateinit var files: BlobFiles
    private lateinit var db: CampusLifeDatabase
    private lateinit var items: UserData
    private lateinit var campus: Campus
    private lateinit var captures: Captures
    private lateinit var recorder: FakeRecorder
    private lateinit var recordings: Recordings
    private lateinit var photos: Photos

    @Before
    fun open() {
        root = folder.newFolder("recordings")
        files = BlobFiles(folder.newFolder("blobs"))
        openDatabase()
        recorder = FakeRecorder()
        recordings = Recordings(root, campus, captures, { recorder }, clock)
        photos = Photos(captures, recordings, clock, File(folder.root, "photos"))
    }

    private fun openDatabase() {
        db = memoryDatabase()
        val wall = Clock.fixed(Instant.ofEpochMilli(START_WALL), ZoneOffset.UTC)
        items = UserData(db)
        campus = Campus(items)
        captures = Captures(ownerOf(db, files), files, wall)
    }

    @After
    fun close() = db.close()

    @Test
    fun `a recording is of its course's lecture session today, found or made as it starts, and links only that`() {
        val course = campus.addCourse("자료구조", CourseFields())

        val first = recordings.start(course)
        assertEquals(Recordings.State.Recording(first, course, paused = false, CloudPolicy.LOCAL_ONLY), recordings.state.value)
        recorder.write("abc")
        recordings.stop()
        val second = recordings.start(course)
        recorder.write("de")
        recordings.stop()

        val session = items.items().single { it.kind == ItemKind.LECTURE_SESSION }
        assertEquals(LectureSessionFields(course, LocalDay(LocalDate.of(2026, 3, 2), "Asia/Seoul")), session.typedFields())
        val commits = db.commits()
        assertEquals(listOf(first, second), commits.map { it.id })
        for (commit in commits) {
            assertEquals(Origin(OriginType.RECORD), commit.origin)
            assertEquals(listOf(CaptureLink(CaptureLinkType.ABOUT, "item:${session.id}")), commit.links)
        }
        assertEquals(Recordings.State.Idle, recordings.state.value)
    }

    @Test
    fun `no segment is a file of the capture until the recording is sealed`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        clock.advance(60_000)
        recorder.rotate()
        recorder.write("de")

        assertEquals(0, captures.fileCount(id))
        assertEquals("no segment is in the store", emptyList<String>(), File(folder.root, "blobs").list().orEmpty().toList())

        recordings.stop()

        assertEquals(2, db.commits().single().attachments.size)
    }

    @Test
    fun `the segments go out in order as audio segments of the course's policy, with the recording's timeline`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.BLOCKED))
        recorder.startTakesNs = ms(3)

        recordings.start(course)
        recorder.write("abc")
        clock.advance(60_000)
        recorder.rotate()
        recorder.write("de")
        clock.advance(10_000)
        recordings.pause()
        assertEquals(true, (recordings.state.value as Recordings.State.Recording).paused)
        clock.advance(30_000)
        recordings.resume()
        clock.advance(5_000)
        recordings.stop()

        val capture = db.commits().single()
        assertEquals(
            listOf(
                Segment(ABC_SHA, 0, CloudPolicy.BLOCKED),
                Segment(DE_SHA, 1, CloudPolicy.BLOCKED),
            ),
            capture.attachments.map {
                assertEquals(AttachmentRole.AUDIO_SEGMENT to "audio/mp4", it.role to it.declaredMime)
                Segment(it.blobSha256, it.seq, it.cloudPolicy)
            },
        )
        assertEquals(
            Timeline(
                bootId = BOOT,
                anchors = listOf(TimelineAnchor(START_WALL, START_MONO), TimelineAnchor(START_WALL + 105_003, START_MONO + ms(105_003))),
                startUncertaintyMs = 3,
                events = listOf(
                    // The start lies within its uncertainty after START; the first segment is media position 0.
                    event(START, 0, 0),
                    event(SEGMENT_OPEN, 3, 0),
                    event(SEGMENT_CLOSE, 60_003, 60_000),
                    event(SEGMENT_OPEN, 60_003, 60_000),
                    event(PAUSE, 70_003, 70_000),
                    event(RESUME, 100_003, 70_000),
                    event(SEGMENT_CLOSE, 105_003, 75_000),
                    event(STOP, 105_003, 75_000),
                ),
            ),
            capture.timeline,
        )
        assertEquals(listOf("start", "pause", "resume", "stop"), recorder.calls)
    }

    @Test
    fun `segments of a course without a policy of its own are local only`() {
        recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        recordings.stop()

        assertEquals(listOf(CloudPolicy.LOCAL_ONLY), db.commits().single().attachments.map { it.cloudPolicy })
    }

    @Test
    fun `a call or a silenced microphone is a span the next resume closes, and one going on through a pause opens again as it resumes`() {
        recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        clock.advance(10_000)
        recordings.interrupted(true)
        recordings.interrupted(true)
        clock.advance(5_000)
        recordings.interrupted(false)
        clock.advance(1_000)
        recordings.silenced(true)
        clock.advance(1_000)
        recordings.pause()
        recordings.silenced(false)
        recordings.interrupted(true)
        clock.advance(10_000)
        recordings.resume()
        clock.advance(1_000)
        recordings.stop()

        assertEquals(
            listOf(
                event(START, 0, 0),
                event(SEGMENT_OPEN, 0, 0),
                event(INTERRUPTED, 10_000, 10_000),
                event(RESUME, 15_000, 15_000),
                event(SILENCED, 16_000, 16_000),
                event(PAUSE, 17_000, 17_000),
                event(RESUME, 27_000, 17_000),
                event(RESUME, 27_000, 17_000),
                // the call that began while paused has not ended
                event(INTERRUPTED, 27_000, 17_000),
                event(SEGMENT_CLOSE, 28_000, 18_000),
                event(STOP, 28_000, 18_000),
            ),
            db.commits().single().timeline!!.events,
        )
    }

    @Test
    fun `a call that begins while paused and goes on past the resume is recorded from the resume`() {
        recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        clock.advance(1_000)
        recordings.pause()
        recordings.interrupted(true)
        clock.advance(1_000)
        recordings.resume()
        clock.advance(1_000)
        recordings.interrupted(false)
        recordings.stop()

        assertEquals(
            listOf(
                event(START, 0, 0),
                event(SEGMENT_OPEN, 0, 0),
                event(PAUSE, 1_000, 1_000),
                event(RESUME, 2_000, 1_000),
                event(INTERRUPTED, 2_000, 1_000),
                event(RESUME, 3_000, 2_000),
                event(SEGMENT_CLOSE, 3_000, 2_000),
                event(STOP, 3_000, 2_000),
            ),
            db.commits().single().timeline!!.events,
        )
    }

    @Test
    fun `a recording started during a call or on a silenced microphone is interrupted and silenced from its start`() {
        recordings.interrupted(true)
        recordings.silenced(true)

        recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        clock.advance(1_000)
        recordings.stop()

        assertEquals(
            listOf(
                event(START, 0, 0),
                event(INTERRUPTED, 0, 0),
                event(SILENCED, 0, 0),
                event(SEGMENT_OPEN, 0, 0),
                event(SEGMENT_CLOSE, 1_000, 1_000),
                event(STOP, 1_000, 1_000),
            ),
            db.commits().single().timeline!!.events,
        )
    }

    @Test
    fun `the session is of the day in the display zone, which is not the UTC day before 9 am in Seoul`() {
        clock.wall = Instant.parse("2026-03-01T15:30:00Z").toEpochMilli()
        val course = campus.addCourse("자료구조", CourseFields())

        recordings.start(course)
        recorder.write("abc")
        recordings.stop()

        val session = items.items().single { it.kind == ItemKind.LECTURE_SESSION }
        assertEquals(LectureSessionFields(course, LocalDay(LocalDate.of(2026, 3, 2), "Asia/Seoul")), session.typedFields())
    }

    @Test
    fun `the start uncertainty rounds the time the recorder took to start up to a whole millisecond`() {
        recorder.startTakesNs = 2_500_000

        recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        recordings.stop()

        assertEquals(3L, db.commits().single().timeline!!.startUncertaintyMs)
    }

    @Test
    fun `a photo added to the recording's capture does not cost it a segment`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        captures.addFile(id, "칠판".byteInputStream(), Captures.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))

        recordings.stop()

        assertEquals(
            listOf(ABC_SHA to 0L),
            db.commits().single().attachments.filter { it.role == AttachmentRole.AUDIO_SEGMENT }.map { it.blobSha256 to it.seq },
        )
    }

    @Test
    fun `a photo taken while recording is a photo of the recording's capture, at its shutter, of the course's policy, with no seq`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.BLOCKED)))
        recorder.write("abc")
        clock.advance(1_000)
        val shot = photos.shutter()
        clock.advance(500)

        assertEquals(id, photos.keep(shot, "칠판"))
        recordings.stop()

        val attachments = db.commits().single().attachments
        assertEquals(listOf(AttachmentRole.PHOTO, AttachmentRole.AUDIO_SEGMENT), attachments.map { it.role })
        val photo = attachments.first()
        assertEquals(null, photo.seq)
        assertEquals(START_MONO + ms(1_000), photo.capturedMonoNs)
        assertEquals(Instant.ofEpochMilli(START_WALL + 1_000), photo.capturedAt)
        assertEquals(CapturedAtPrecision.EXACT, photo.capturedAtPrecision)
        assertEquals(CloudPolicy.BLOCKED, photo.cloudPolicy)
        assertEquals("image/jpeg", photo.declaredMime)
        assertEquals(listOf(ABC_SHA to 0L), attachments.drop(1).map { it.blobSha256 to it.seq })
    }

    @Test
    fun `a photo taken with no recording going on is a camera capture of its own, sealed at once, local only`() {
        clock.advance(1_000)
        val id = photos.keep(photos.shutter(), "칠판")

        val capture = db.commits().single()
        assertEquals(id, capture.id)
        assertEquals(Origin(OriginType.CAMERA), capture.origin)
        assertEquals(emptyList<CaptureLink>(), capture.links)
        val photo = capture.attachments.single()
        assertEquals(AttachmentRole.PHOTO, photo.role)
        assertEquals(CloudPolicy.LOCAL_ONLY, photo.cloudPolicy)
        assertEquals(START_MONO + ms(1_000), photo.capturedMonoNs)
        assertEquals(null, photo.seq)
    }

    @Test
    fun `a photo whose recording ended as it was taken is a capture of its own, linked to the recording's session`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED))
        val recording = recordings.start(course)
        recorder.write("abc")
        val shot = photos.shutter()
        recordings.stop()

        val id = photos.keep(shot, "칠판")

        val commits = db.commits().associateBy { it.id }
        val links = commits.getValue(recording).links
        assertEquals(listOf(AttachmentRole.AUDIO_SEGMENT), commits.getValue(recording).attachments.map { it.role })
        val capture = commits.getValue(id)
        assertEquals(Origin(OriginType.CAMERA), capture.origin)
        assertEquals(links, capture.links)
        assertEquals(listOf(AttachmentRole.PHOTO to CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.role to it.cloudPolicy })
    }

    @Test
    fun `a photo whose recording ended as it was taken keeps the recording's policy, though its course was removed meanwhile`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.BLOCKED))
        recordings.start(course)
        recorder.write("abc")
        val shot = photos.shutter()
        recordings.stop()
        campus.remove(course)

        val id = photos.keep(shot, "칠판")

        val capture = db.commits().single { it.id == id }
        assertEquals(listOf(AttachmentRole.PHOTO to CloudPolicy.BLOCKED), capture.attachments.map { it.role to it.cloudPolicy })
    }

    @Test
    fun `a seal cut short goes on from the last segment's seq, whatever photos the capture holds`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        photos.keep(photos.shutter(), "칠판")
        recorder.write("abc")
        recorder.rotate()
        photos.keep(photos.shutter(), "판서")
        recorder.write("de")
        // A seal that added the first segment, then its process died.
        captures.addFile(id, "abc".byteInputStream(), Captures.NewFile(AttachmentRole.AUDIO_SEGMENT, CloudPolicy.LOCAL_ONLY, seq = 0))

        Recordings(root, campus, captures, { FakeRecorder() }, clock).recover()

        val attachments = db.commits().single().attachments
        assertEquals(listOf(null, null), attachments.filter { it.role == AttachmentRole.PHOTO }.map { it.seq })
        assertEquals(
            listOf(ABC_SHA to 0L, DE_SHA to 1L),
            attachments.filter { it.role == AttachmentRole.AUDIO_SEGMENT }.map { it.blobSha256 to it.seq },
        )
    }

    @Test
    fun `a recording that cannot be sealed, as on a full disk, keeps its folder, says so, and is sealed the next time`() {
        val blobs = File(folder.root, "blobs")
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        blobs.setWritable(false)
        try {
            recordings.stop()

            assertEquals(Recordings.State.Idle, recordings.state.value)
            assertTrue(File(root, id).isDirectory)
            assertEquals(Seal.OPEN, captures.sealOf(id))
            assertEquals(listOf(id), recordings.unsealed.value)
        } finally {
            blobs.setWritable(true)
        }

        recordings.recover()

        assertEquals(listOf(ABC_SHA), db.commits().single { it.id == id }.attachments.map { it.blobSha256 })
        assertEquals(emptyList<String>(), recordings.unsealed.value)
        assertFalse(File(root, id).exists())
    }

    @Test
    fun `a recording capture opened by a process that died before it made the folder is dropped`() {
        val orphan = captures.open(Origin(OriginType.RECORD))
        val photo = captures.open(Origin(OriginType.CAMERA))

        recordings.recover()

        assertNull(captures.sealOf(orphan))
        assertEquals(Seal.OPEN, captures.sealOf(photo))
        assertEquals(listOf(photo), captures.listed().map { it.id })
    }

    @Test
    fun `the folder of a recording sealed just before its process died is deleted, and the capture is not sent twice`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        val left = folder.newFolder("left")
        File(root, id).copyRecursively(left, overwrite = true)
        recordings.stop()
        // the process died after the seal and before the folder was deleted
        left.copyRecursively(File(root, id), overwrite = true)

        val next = Recordings(root, campus, captures, { FakeRecorder() }, clock)
        next.recover()

        assertFalse(File(root, id).exists())
        assertEquals(listOf(id), db.commits().map { it.id })
        assertEquals(emptyList<Recordings.Recovered>(), next.recovered.value)
    }

    @Test
    fun `a dead recording with no journal is sealed at the most restrictive policy`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED)))
        recorder.write("abc")
        assertTrue(File(root, "$id/recording.json").delete())

        Recordings(root, campus, captures, { FakeRecorder() }, clock).recover()

        assertEquals(listOf(CloudPolicy.BLOCKED), db.commits().single().attachments.map { it.cloudPolicy })
    }

    @Test
    fun `a dead recording whose journal is damaged is sealed at the most restrictive policy, with no timeline`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED))
        val dead = listOf("", "{", "[]", "{}").map { damaged -> deadRecording(course, "abc").also { journal(it).writeText(damaged) } }

        val next = nextProcess()
        next.recover()

        val commits = db.commits()
        assertEquals(dead.toSet(), commits.map { it.id }.toSet())
        assertEquals(List(dead.size) { listOf(ABC_SHA to CloudPolicy.BLOCKED) }, commits.map { sealed -> sealed.attachments.map { it.blobSha256 to it.cloudPolicy } })
        assertEquals(List(dead.size) { null }, commits.map { it.timeline })
        assertEquals(emptyList<Recordings.Recovered>(), next.recovered.value)
        assertEquals(emptyList<String>(), next.unsealed.value)
    }

    /** #221: one read that fails is not a recording without a journal. */
    @Test
    fun `a dead recording whose journal fails to be read is not sealed, and is sealed whole once it reads again`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED))
        val id = deadRecording(course, "abc")
        val timeline = journalTimeline(id)
        assertTrue(journal(id).setReadable(false))

        val next = nextProcess()
        next.recover()

        assertEquals(Seal.OPEN, captures.sealOf(id))
        assertEquals(emptyList<CaptureCommit>(), db.commits())
        assertTrue(File(root, "$id/seg-00000.m4a").isFile)
        assertEquals(listOf(id), next.unsealed.value)
        assertEquals(emptyList<Recordings.Recovered>(), next.recovered.value)

        assertTrue(journal(id).setReadable(true))
        val later = nextProcess()
        later.recover()

        val capture = db.commits().single()
        assertEquals(id, capture.id)
        assertEquals(listOf(ABC_SHA to CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.blobSha256 to it.cloudPolicy })
        assertEquals(timeline, capture.timeline)
        assertEquals(listOf(Recordings.Recovered(id, course, Instant.ofEpochMilli(START_WALL))), later.recovered.value)
        assertEquals(emptyList<String>(), later.unsealed.value)
        assertFalse(File(root, id).exists())
    }

    @Test
    fun `a dead recording whose capture is gone and whose journal fails to be read is revived whole once it reads again`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED))
        val lost = deadRecording(course, "abc")
        val timeline = journalTimeline(lost)
        makeDatabaseAnew()
        val dayLater = Clock.fixed(Instant.ofEpochMilli(START_WALL).plusSeconds(86_400), ZoneOffset.UTC)
        fun processDayLater() = Recordings(root, campus, Captures(ownerOf(db, files), files, dayLater), { FakeRecorder() }, clock)
        assertTrue(journal(lost).setReadable(false))

        val next = processDayLater()
        next.recover()

        assertEquals(emptyList<Captures.Listed>(), captures.listed())
        assertTrue(File(root, "$lost/seg-00000.m4a").isFile)
        assertEquals(listOf(lost), next.unsealed.value)

        assertTrue(journal(lost).setReadable(true))
        val later = processDayLater()
        later.recover()

        val capture = db.commits().single()
        assertEquals(listOf(capture.id), captures.listed().map { it.id })
        assertEquals(Instant.ofEpochMilli(START_WALL), capture.createdAt)
        assertEquals("되살린 녹음, 2026-03-02 09:00 시작", capture.userNote)
        assertEquals(listOf(ABC_SHA to CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.blobSha256 to it.cloudPolicy })
        assertEquals(timeline, capture.timeline)
        assertEquals(listOf(Recordings.Recovered(capture.id, course, Instant.ofEpochMilli(START_WALL))), later.recovered.value)
        assertFalse(File(root, lost).exists())
    }

    @Test
    fun `a journal that fails to be read does not keep the recordings after it from being sealed`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED))
        val (failing, after) = List(2) { deadRecording(course, "abc") }.sorted()
        assertTrue(journal(failing).setReadable(false))

        val next = nextProcess()
        next.recover()

        assertEquals(listOf(failing), next.unsealed.value)
        val capture = db.commits().single()
        assertEquals(after, capture.id)
        assertEquals(listOf(CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.cloudPolicy })
        assertEquals(listOf(after), next.recovered.value.map { it.captureId })
    }

    @Test
    fun `a recording that stops is sealed from the timeline it has, whether or not its journal reads`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED)))
        recorder.write("abc")
        // Nor can it be written, or the stop would put a journal that reads in its place.
        assertTrue(File(root, "$id/recording.json.partial").mkdir())
        assertTrue(journal(id).setReadable(false))

        recordings.stop()

        val capture = db.commits().single()
        assertEquals(id, capture.id)
        assertEquals(listOf(ABC_SHA to CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.blobSha256 to it.cloudPolicy })
        assertEquals(listOf(START, SEGMENT_OPEN, SEGMENT_CLOSE, STOP), capture.timeline!!.events.map { it.type })
        assertEquals(emptyList<String>(), recordings.unsealed.value)
        assertFalse(File(root, id).exists())
    }

    @Test
    fun `a recording that fails as it starts, with sound, is sealed from the timeline it has`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED))
        recorder.failOnceRunning = IOException("the recorder failed as it started")

        assertThrows(IOException::class.java) { recordings.start(course) }

        val capture = db.commits().single()
        assertEquals(listOf(CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.cloudPolicy })
        assertEquals(listOf(START, SEGMENT_OPEN), capture.timeline!!.events.map { it.type })
        assertEquals(Recordings.State.Idle, recordings.state.value)
    }

    @Test
    fun `a recording that fails as it starts, with sound, is sealed though its journal fails to be read`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED))
        recorder.onceOpen = { assertTrue(File(it.parentFile, "recording.json").setReadable(false)) }
        recorder.failOnceRunning = IOException("the recorder failed as it started")

        assertThrows(IOException::class.java) { recordings.start(course) }

        assertEquals(emptyList<String>(), recordings.unsealed.value)
        val capture = db.commits().single()
        assertEquals(listOf(ABC_SHA to CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.blobSha256 to it.cloudPolicy })
        assertEquals(listOf(START, SEGMENT_OPEN), capture.timeline!!.events.map { it.type })
        assertFalse(File(root, capture.id).exists())
    }

    @Test
    fun `a dead recording that holds photos alone and whose journal fails to be read keeps them, and is sealed whole once it reads again`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED)))
        photos.keep(photos.shutter(), "칠판")
        val timeline = journalTimeline(id)
        assertTrue(journal(id).setReadable(false))

        val next = nextProcess()
        next.recover()

        assertEquals(Seal.OPEN, captures.sealOf(id))
        assertEquals(emptyList<CaptureCommit>(), db.commits())
        assertEquals(listOf(id), next.unsealed.value)
        assertTrue(File(root, id).isDirectory)

        assertTrue(journal(id).setReadable(true))
        val later = nextProcess()
        later.recover()

        val capture = db.commits().single()
        assertEquals(id, capture.id)
        assertEquals(listOf(AttachmentRole.PHOTO to CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.role to it.cloudPolicy })
        assertEquals(timeline, capture.timeline)
        assertEquals(emptyList<String>(), later.unsealed.value)
        assertFalse(File(root, id).exists())
    }

    @Test
    fun `a dead recording sealed partway whose journal fails to be read is not sealed, and goes on whole once it reads again`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED)))
        recorder.write("abc")
        recorder.rotate()
        recorder.write("de")
        val timeline = journalTimeline(id)
        // The process died after the first segment was added and before the seal.
        captures.addFile(id, "abc".byteInputStream(), Captures.NewFile(AttachmentRole.AUDIO_SEGMENT, CloudPolicy.CLOUD_ALLOWED, seq = 0))
        assertTrue(journal(id).setReadable(false))

        val next = nextProcess()
        next.recover()

        assertEquals(Seal.OPEN, captures.sealOf(id))
        assertEquals(emptyList<CaptureCommit>(), db.commits())
        assertEquals(listOf(id), next.unsealed.value)
        assertEquals(1, captures.fileCount(id))

        assertTrue(journal(id).setReadable(true))
        nextProcess().recover()

        val capture = db.commits().single()
        assertEquals(
            listOf(Segment(ABC_SHA, 0, CloudPolicy.CLOUD_ALLOWED), Segment(DE_SHA, 1, CloudPolicy.CLOUD_ALLOWED)),
            capture.attachments.map { Segment(it.blobSha256, it.seq, it.cloudPolicy) },
        )
        assertEquals(timeline, capture.timeline)
        assertFalse(File(root, id).exists())
    }

    @Test
    fun `the folder of a sealed recording is deleted though its journal fails to be read`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        val left = folder.newFolder("left")
        File(root, id).copyRecursively(left, overwrite = true)
        recordings.stop()
        left.copyRecursively(File(root, id), overwrite = true)
        assertTrue(journal(id).setReadable(false))

        val next = nextProcess()
        next.recover()

        assertFalse(File(root, id).exists())
        assertEquals(emptyList<String>(), next.unsealed.value)
        assertEquals(listOf(id), db.commits().map { it.id })
    }

    @Test
    fun `a dead recording that held nothing is dropped though its journal fails to be read`() {
        val course = campus.addCourse("자료구조", CourseFields())
        val open = deadRecording(course, "")
        val lost = deadRecording(course, "")
        db.captures().remove(lost)
        for (id in listOf(open, lost)) assertTrue(journal(id).setReadable(false))

        val next = nextProcess()
        next.recover()

        assertEquals(emptyList<Captures.Listed>(), captures.listed())
        assertEquals(emptyList<String>(), next.unsealed.value)
        assertFalse(File(root, open).exists() || File(root, lost).exists())
    }

    @Test
    fun `the folder of a recording revived and sealed is deleted though its journal fails to be read`() {
        val lost = twoSegmentsWithoutCapture()
        whileNoCopyFits { nextProcess().recover() }
        val left = folder.newFolder("left")
        File(root, lost).copyRecursively(left, overwrite = true)
        nextProcess().recover()
        val revived = captures.listed().map { it.id }
        assertEquals(1, revived.size)
        left.copyRecursively(File(root, lost), overwrite = true)
        assertTrue(journal(lost).setReadable(false))

        val next = nextProcess()
        next.recover()

        assertFalse(File(root, lost).exists())
        assertEquals(emptyList<String>(), next.unsealed.value)
        assertEquals(revived, captures.listed().map { it.id })
    }

    @Test
    fun `a recording whose journal cannot be written once the recorder runs stops the recorder, so the microphone is not left open`() {
        val course = campus.addCourse("자료구조", CourseFields())
        recorder.beforeOpen = { it.parentFile!!.setWritable(false) }
        var dir: File? = null
        try {
            assertThrows(IOException::class.java) { recordings.start(course) }
            dir = root.listFiles { file -> file.isDirectory }.orEmpty().singleOrNull()
        } finally {
            root.listFiles().orEmpty().forEach { it.setWritable(true) }
        }

        assertEquals(listOf("start", "stop"), recorder.calls)
        assertEquals(Recordings.State.Idle, recordings.state.value)
        assertEquals(emptyList<Captures.Listed>(), captures.listed())
        dir?.deleteRecursively()
    }

    @Test
    fun `seeing the recovered recordings does not wait for a seal going on`() {
        recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        val gate = CountDownLatch(1)
        recorder.stopGate = gate
        val stopper = thread { recordings.stop() }
        assertTrue(recorder.stopping.await(5, TimeUnit.SECONDS))

        val seer = thread { recordings.dismissRecovered() }
        seer.join(5_000)
        val waited = seer.isAlive
        gate.countDown()
        stopper.join()
        seer.join()

        assertFalse(waited)
    }

    @Test
    fun `a silenced microphone that goes on through a pause is recorded again from the resume`() {
        recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        clock.advance(1_000)
        recordings.pause()
        recordings.silenced(true)
        clock.advance(1_000)
        recordings.resume()
        clock.advance(1_000)
        recordings.silenced(false)
        recordings.stop()

        assertEquals(
            listOf(
                event(START, 0, 0),
                event(SEGMENT_OPEN, 0, 0),
                event(PAUSE, 1_000, 1_000),
                event(RESUME, 2_000, 1_000),
                event(SILENCED, 2_000, 1_000),
                event(RESUME, 3_000, 2_000),
                event(SEGMENT_CLOSE, 3_000, 2_000),
                event(STOP, 3_000, 2_000),
            ),
            db.commits().single().timeline!!.events,
        )
    }

    @Test
    fun `a microphone silenced as one recording stops does not silence the next`() {
        val course = campus.addCourse("자료구조", CourseFields())
        recordings.start(course)
        recorder.write("abc")
        recordings.silenced(true)
        recordings.stop()

        recordings.start(course)
        recorder.write("de")
        clock.advance(1_000)
        recordings.stop()

        assertEquals(listOf(START, SEGMENT_OPEN, SEGMENT_CLOSE, STOP), db.commits().last().timeline!!.events.map { it.type })
    }

    @Test
    fun `a recording whose journal cannot be written as it stops, as on a full disk, still ends and is named unsealed`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        // The disk is full: neither the journal nor a Blob can be written.
        assertTrue(File(root, "$id/recording.json.partial").mkdir())
        val blobs = File(folder.root, "blobs")
        blobs.setWritable(false)
        try {
            runCatching { recordings.stop() }

            assertEquals(Recordings.State.Idle, recordings.state.value)
            assertEquals(listOf(id), recordings.unsealed.value)
            assertTrue(File(root, id).isDirectory)
        } finally {
            blobs.setWritable(true)
        }
    }

    @Test
    fun `a recording whose journal cannot be written as a segment rotates ends there, and nothing escapes the recorder`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        assertTrue(File(root, "$id/recording.json.partial").mkdir())

        recorder.rotate()

        assertEquals(Recordings.State.Idle, recordings.state.value)
        assertEquals(listOf("start", "stop"), recorder.calls)
        val capture = db.commits().single()
        assertEquals(id, capture.id)
        assertEquals(listOf(ABC_SHA), capture.attachments.map { it.blobSha256 })
        assertEquals(STOP, capture.timeline!!.events.last().type)
    }

    @Test
    fun `recovered recordings that cannot be listed on disk are all still sealed, and listed for now`() {
        val course = campus.addCourse("자료구조", CourseFields())
        val first = recordings.start(course)
        recorder.write("abc")
        val other = FakeRecorder()
        val second = Recordings(root, campus, captures, { other }, clock).start(course)
        other.write("de")
        assertTrue(File(root, "recovered.json.partial").mkdir())

        val next = Recordings(root, campus, captures, { FakeRecorder() }, clock)
        next.recover()

        assertEquals(setOf(first, second), db.commits().map { it.id }.toSet())
        assertEquals(setOf(first, second), next.recovered.value.map { it.captureId }.toSet())
        next.dismissRecovered()
        assertEquals(emptyList<Recordings.Recovered>(), next.recovered.value)
    }

    @Test
    fun `a recording whose process died is sealed from what it left, its open segment too, and shown as recovered`() {
        val course = campus.addCourse("자료구조", CourseFields())
        val id = recordings.start(course)
        recorder.write("abc")
        clock.advance(60_000)
        recorder.rotate()
        recorder.write("de")

        val next = Recordings(root, campus, captures, { FakeRecorder() }, clock)
        next.recover()

        val capture = db.commits().single()
        assertEquals(id, capture.id)
        assertEquals(listOf(ABC_SHA to 0L, DE_SHA to 1L), capture.attachments.map { it.blobSha256 to it.seq })
        assertEquals(listOf(START, SEGMENT_OPEN, SEGMENT_CLOSE, SEGMENT_OPEN), capture.timeline!!.events.map { it.type })
        assertEquals(listOf(TimelineAnchor(START_WALL, START_MONO)), capture.timeline!!.anchors)
        val recovered = listOf(Recordings.Recovered(id, course, Instant.ofEpochMilli(START_WALL)))
        assertEquals(recovered, next.recovered.value)
        assertEquals(Recordings.State.Idle, next.state.value)
        assertFalse(File(root, id).exists())

        val later = Recordings(root, campus, captures, { FakeRecorder() }, clock)
        assertEquals(recovered, later.recovered.value)
        later.dismissRecovered()
        assertEquals(emptyList<Recordings.Recovered>(), Recordings(root, campus, captures, { FakeRecorder() }, clock).recovered.value)
    }

    @Test
    fun `the empty file a dead recording was writing when it died is dropped`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        recorder.rotate()

        Recordings(root, campus, captures, { FakeRecorder() }, clock).recover()

        assertEquals(listOf(ABC_SHA to 0L), db.commits().single { it.id == id }.attachments.map { it.blobSha256 to it.seq })
    }

    @Test
    fun `a recording that died as it began left nothing, and its capture is dropped rather than refused by the Hub`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))

        val next = Recordings(root, campus, captures, { FakeRecorder() }, clock)
        next.recover()

        assertEquals(emptyList<CaptureCommit>(), db.commits())
        assertNull(captures.sealOf(id))
        assertEquals(emptyList<Recordings.Recovered>(), next.recovered.value)
        assertFalse(File(root, id).exists())
    }

    @Test
    fun `a recording stopped before it wrote anything is dropped`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))

        recordings.stop()

        assertEquals(emptyList<CaptureCommit>(), db.commits())
        assertNull(captures.sealOf(id))
        assertEquals(Recordings.State.Idle, recordings.state.value)
    }

    @Test
    fun `a dead recording sealed partway goes on from the files it already holds`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        recorder.rotate()
        recorder.write("de")
        // the process died after the first segment was added and before the seal
        captures.addFile(id, "abc".byteInputStream(), Captures.NewFile(AttachmentRole.AUDIO_SEGMENT, CloudPolicy.LOCAL_ONLY, declaredMime = "audio/mp4", seq = 0))

        Recordings(root, campus, captures, { FakeRecorder() }, clock).recover()

        assertEquals(listOf(ABC_SHA to 0L, DE_SHA to 1L), db.commits().single().attachments.map { it.blobSha256 to it.seq })
    }

    /** #215: the platform deletes a corrupt database and makes it anew, and the recording's Capture goes with it. */
    @Test
    fun `a dead recording whose database was made anew is sealed in a new capture, its segments, policy and timeline as they were`() {
        val course = campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED))
        val lost = recordings.start(course)
        recorder.write("abc")
        clock.advance(60_000)
        recorder.rotate()
        recorder.write("de")
        recordings.pause()
        val timeline = journalTimeline(lost)
        makeDatabaseAnew()

        val next = nextProcess()
        next.recover()

        val capture = db.commits().single()
        assertNotEquals(lost, capture.id)
        assertEquals(Origin(OriginType.RECORD), capture.origin)
        assertEquals(emptyList<CaptureLink>(), capture.links)
        assertEquals("되살린 녹음, 2026-03-02 09:00 시작", capture.userNote)
        assertEquals(listOf(ABC_SHA to 0L, DE_SHA to 1L), capture.attachments.map { it.blobSha256 to it.seq })
        assertEquals(setOf(AttachmentRole.AUDIO_SEGMENT), capture.attachments.map { it.role }.toSet())
        assertEquals(setOf(CloudPolicy.CLOUD_ALLOWED), capture.attachments.map { it.cloudPolicy }.toSet())
        assertEquals(listOf(START, SEGMENT_OPEN, SEGMENT_CLOSE, SEGMENT_OPEN, PAUSE), timeline.events.map { it.type })
        assertEquals(timeline, capture.timeline)
        assertEquals(listOf(Recordings.Recovered(capture.id, course, Instant.ofEpochMilli(START_WALL))), next.recovered.value)
        assertFalse(File(root, lost).exists())
    }

    @Test
    fun `a dead recording whose capture is gone and whose journal is damaged is kept, at the most restrictive policy`() {
        val lost = recordings.start(campus.addCourse("자료구조", CourseFields(defaultCloudPolicy = CloudPolicy.CLOUD_ALLOWED)))
        recorder.write("abc")
        File(root, "$lost/recording.json").writeText("{")
        makeDatabaseAnew()

        nextProcess().recover()

        val capture = db.commits().single()
        assertEquals("되살린 녹음, 시작 시각을 알 수 없음", capture.userNote)
        assertEquals(listOf(ABC_SHA to CloudPolicy.BLOCKED), capture.attachments.map { it.blobSha256 to it.cloudPolicy })
        assertNull(capture.timeline)
        assertFalse(File(root, lost).exists())
    }

    @Test
    fun `a revival that fails, as on a full disk, leaves no capture, keeps the folder, says so, and is done the next time`() {
        val lost = twoSegmentsWithoutCapture()

        val next = nextProcess()
        whileNoCopyFits { next.recover() }

        assertEquals(emptyList<Captures.Listed>(), captures.listed())
        assertEquals(listOf(lost), next.unsealed.value)
        assertTrue(File(root, lost).isDirectory)

        next.recover()

        assertEquals(listOf(ABC_SHA to 0L, DE_SHA to 1L), db.commits().single().attachments.map { it.blobSha256 to it.seq })
        assertEquals(emptyList<String>(), next.unsealed.value)
        assertFalse(File(root, lost).exists())
    }

    @Test
    fun `a revival whose process died before its folder was deleted whole is not made a second capture`() {
        val lost = twoSegmentsWithoutCapture()
        whileNoCopyFits { nextProcess().recover() }
        val left = folder.newFolder("left")
        File(root, lost).copyRecursively(left, overwrite = true)
        nextProcess().recover()
        val revived = captures.listed().map { it.id }
        assertEquals(1, revived.size)

        // the process died after the seal, with none, one or both of the segments deleted
        for (deleted in listOf(emptyList(), listOf("seg-00000.m4a"), listOf("seg-00000.m4a", "seg-00001.m4a"))) {
            left.copyRecursively(File(root, lost), overwrite = true)
            for (name in deleted) assertTrue(File(root, "$lost/$name").delete())

            val next = nextProcess()
            next.recover()

            assertEquals("the recording is in two captures, with $deleted deleted", revived, captures.listed().map { it.id })
            assertEquals(revived, next.recovered.value.map { it.captureId })
            assertFalse(File(root, lost).exists())
        }
    }

    /** What a deletion for good asks (D53): the folder of the Capture or the one it was revived from, and no other recording's. */
    @Test
    fun `what is left of a recording to be deleted goes, and a recording not stored yet stays`() {
        val lost = twoSegmentsWithoutCapture()
        whileNoCopyFits { nextProcess().recover() }
        val left = folder.newFolder("left")
        File(root, lost).copyRecursively(left, overwrite = true)
        val next = nextProcess()
        next.recover()
        val revived = captures.listed().single().id
        for (name in listOf(lost, revived)) left.copyRecursively(File(root, name), overwrite = true)
        val going = next.start(campus.addCourse("다른 과목", CourseFields()))

        fun folders() = root.listFiles { file -> file.isDirectory }.orEmpty().map { it.name }.toSet()

        next.forget(setOf("another"), emptySet())
        assertEquals(setOf(lost, revived, going), folders())

        next.forget(setOf(revived, going), emptySet())
        assertEquals(setOf(going), folders())
    }

    /** As of an original no row names after the database was lost (D53): no Capture tells its folder, and [Recordings.recover] would revive it. */
    @Test
    fun `a sound to be deleted goes from a folder without a Capture by its bytes, and every other sound stays`() {
        val lost = twoSegmentsWithoutCapture()
        val next = nextProcess()
        fun left() = File(root, lost).listFiles().orEmpty().filter { it.name.startsWith("seg-") && it.length() > 0 }.map(BlobFiles::sha256Of)

        val silent = File(root, "without sound").apply { mkdirs() }

        next.forget(emptySet(), setOf("ab".repeat(32)))
        assertEquals(setOf(ABC_SHA, DE_SHA), left().toSet())
        next.forget(emptySet(), setOf(ABC_SHA))
        assertEquals(listOf(DE_SHA), left())
        next.forget(emptySet(), setOf(DE_SHA))

        assertFalse("its journal is left", File(root, lost).exists())
        assertTrue("a folder that held none of it went", silent.exists())
        next.recover()
        assertEquals(emptyList<String>(), captures.listed().map { it.id })
    }

    @Test
    fun `a recording not taken in again yet that lost a part of its sound is revived from the rest`() {
        twoSegmentsWithoutCapture()
        val next = nextProcess()

        next.forget(emptySet(), setOf(ABC_SHA))
        next.recover()

        assertEquals(listOf(DE_SHA), db.commits().single().attachments.map { it.blobSha256 })
    }

    /** What is stored is not to be deleted then: the next start would take it in anew from here. */
    @Test
    fun `a sound that cannot be deleted from its folder is said not to be`() {
        val lost = twoSegmentsWithoutCapture()
        val sealed = captures.capture(Origin(OriginType.RECORD), listOf(Captures.Incoming({ "abc".byteInputStream() }, Captures.NewFile(AttachmentRole.AUDIO_SEGMENT, CloudPolicy.LOCAL_ONLY, seq = 0))))
        File(root, lost).copyRecursively(File(root, sealed))
        val next = nextProcess()
        for (folder in listOf(lost, sealed)) assertTrue(File(root, folder).setWritable(false))

        try {
            assertThrows(IOException::class.java) { next.forget(emptySet(), setOf(ABC_SHA)) }
            assertThrows(IOException::class.java) { next.forget(setOf(sealed), emptySet()) }
        } finally {
            for (folder in listOf(lost, sealed)) File(root, folder).setWritable(true)
        }
    }

    @Test
    fun `a recording whose folder cannot be listed is not taken for an empty one`() {
        val lost = twoSegmentsWithoutCapture()
        val next = nextProcess()
        assertTrue(File(root, lost).setReadable(false))

        next.recover()

        assertEquals(listOf(lost), next.unsealed.value)
        assertTrue(File(root, lost).setReadable(true))
        next.recover()
        assertEquals(listOf(ABC_SHA, DE_SHA), db.commits().single().attachments.map { it.blobSha256 })
    }

    @Test
    fun `a recording whose folder cannot be reached keeps its capture`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        val next = nextProcess()
        assertTrue(root.setExecutable(false))
        try {
            next.recover()
        } finally {
            assertTrue(root.setExecutable(true))
        }

        assertEquals("its capture was dropped as an empty one", Seal.OPEN, captures.sealOf(id))
        assertEquals(listOf(id), next.unsealed.value)

        next.recover()
        assertEquals(listOf(id), db.commits().map { it.id })
    }

    /** The Hub orders a lecture session's inputs by when their Captures were made. */
    @Test
    fun `a revived recording was made when it started, not when it was revived`() {
        twoSegmentsWithoutCapture()
        val dayLater = Clock.fixed(Instant.ofEpochMilli(START_WALL).plusSeconds(86_400), ZoneOffset.UTC)

        Recordings(root, campus, Captures(ownerOf(db, files), files, dayLater), { FakeRecorder() }, clock).recover()

        assertEquals(Instant.ofEpochMilli(START_WALL), db.commits().single().createdAt)
    }

    @Test
    fun `a revived recording whose start is unknown was made when it was revived`() {
        val lost = twoSegmentsWithoutCapture()
        assertTrue(File(root, "$lost/recording.json").delete())
        val dayLater = Instant.ofEpochMilli(START_WALL).plusSeconds(86_400)

        Recordings(root, campus, Captures(ownerOf(db, files), files, Clock.fixed(dayLater, ZoneOffset.UTC)), { FakeRecorder() }, clock).recover()

        assertEquals(dayLater, db.commits().single().createdAt)
    }

    @Test
    fun `a recording whose folder names no capture to revive it as, an empty or a torn id, is revived under a new one`() {
        val empty = File(root, twoSegmentsWithoutCapture())
        val torn = File(root, "3e23e816-0039-494a-b389-4f6564e1b134")
        assertTrue(empty.copyRecursively(torn))
        File(empty, "revived-as").writeText("")
        File(torn, "revived-as").writeText("88d4266f-d4e6-4338")

        nextProcess().recover()

        val ids = db.commits().map { it.id }
        assertEquals(2, ids.size)
        assertEquals(ids, ids.map { UUID.fromString(it).toString() })
        assertFalse(empty.exists() || torn.exists())
    }

    /** While a segment is left the id must be too, or the next recovery revives what is left as another capture. */
    @Test
    fun `the id a recording is revived as is deleted after its last segment`() {
        val lost = recordings.start(campus.addCourse("자료구조", CourseFields()))
        repeat(30) {
            recorder.write("소리 $it")
            recorder.rotate()
        }
        recorder.write("끝")
        makeDatabaseAnew()
        val dir = File(root, lost).toPath()

        val deleted = mutableListOf<String>()
        dir.fileSystem.newWatchService().use { watch ->
            val key = dir.register(watch, StandardWatchEventKinds.ENTRY_DELETE)

            nextProcess().recover()

            do {
                checkNotNull(watch.poll(10, TimeUnit.SECONDS)) { "the folder was not deleted" }
                deleted += key.pollEvents().map { it.context().toString() }
            } while (key.reset())
            deleted += key.pollEvents().map { it.context().toString() }
        }

        val segments = deleted.filter { it.startsWith("seg-") }
        assertEquals(31, segments.size)
        assertTrue("$deleted", deleted.indexOf("revived-as") > deleted.indexOf(segments.last()))
    }

    @Test
    fun `the folder of a recording that held nothing goes with no capture for it`() {
        val lost = recordings.start(campus.addCourse("자료구조", CourseFields()))
        makeDatabaseAnew()

        val next = nextProcess()
        next.recover()

        assertEquals(emptyList<Captures.Listed>(), captures.listed())
        assertEquals(emptyList<Recordings.Recovered>(), next.recovered.value)
        assertFalse(File(root, lost).exists())
    }

    @Test
    fun `a recording whose capture is gone as it stops is kept in a new one`() {
        val lost = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        db.captures().remove(lost)

        recordings.stop()

        val capture = db.commits().single()
        assertEquals(listOf(ABC_SHA), capture.attachments.map { it.blobSha256 })
        assertEquals(listOf(START, SEGMENT_OPEN, SEGMENT_CLOSE, STOP), capture.timeline!!.events.map { it.type })
        assertEquals(Recordings.State.Idle, recordings.state.value)
        assertFalse(File(root, lost).exists())
    }

    @Test
    fun `the recording going on in this process is not taken for a dead one`() {
        val id = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")

        recordings.recover()

        assertEquals(Seal.OPEN, captures.sealOf(id))
        assertTrue(recordings.state.value is Recordings.State.Recording)
        recordings.stop()
        assertEquals(listOf(id), db.commits().map { it.id })
    }

    @Test
    fun `a second recording at once, or one of a course not shown, is refused and leaves nothing`() {
        val course = campus.addCourse("자료구조", CourseFields())
        val id = recordings.start(course)
        assertThrows(IllegalStateException::class.java) { recordings.start(course) }
        recorder.write("abc")
        recordings.stop()

        assertThrows(IllegalArgumentException::class.java) { recordings.start("c56a4180-65aa-42ec-a945-5fd21dec0538") }

        assertEquals(listOf(id), captures.listed().map { it.id })
        assertEquals(emptyList<String>(), root.list().orEmpty().filter { File(root, it).isDirectory })
        assertEquals(Recordings.State.Idle, recordings.state.value)
    }

    @Test
    fun `a recorder that cannot start leaves nothing, and says why`() {
        val course = campus.addCourse("자료구조", CourseFields())
        recorder.failStart = IOException("microphone busy")

        assertThrows(IOException::class.java) { recordings.start(course) }

        assertEquals(emptyList<Captures.Listed>(), captures.listed())
        assertEquals(emptyList<String>(), root.list().orEmpty().filter { File(root, it).isDirectory })
        assertEquals(Recordings.State.Idle, recordings.state.value)
    }

    @Test
    fun `a recorder that stops on its own ends the recording with what it wrote`() {
        recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        clock.advance(1_000)

        recorder.fail()

        val capture = db.commits().single()
        assertEquals(listOf(ABC_SHA), capture.attachments.map { it.blobSha256 })
        assertEquals(event(STOP, 1_000, 1_000), capture.timeline!!.events.last())
        assertEquals(Recordings.State.Idle, recordings.state.value)
    }

    @Test
    fun `pausing, resuming or stopping with no recording does nothing`() {
        recordings.pause()
        recordings.resume()
        recordings.interrupted(true)
        recordings.stop()

        assertEquals(Recordings.State.Idle, recordings.state.value)
        assertEquals(emptyList<String>(), recorder.calls)
    }

    /** The camera wrote [content] for [shot], and it is kept. */
    private fun Photos.keep(shot: Photos.Shot, content: String): String {
        shot.file.writeText(content)
        return keep(shot)
    }

    private data class Segment(val sha256: String, val seq: Long?, val policy: CloudPolicy)

    /** The app's process after this one: it knows the folders and the store, and no recording goes on in it. */
    private fun nextProcess() = Recordings(root, campus, captures, { FakeRecorder() }, clock)

    /** A recording of [course] whose process died with [sound] in its one segment; returns its Capture. */
    private fun deadRecording(course: String, sound: String): String {
        val recorder = FakeRecorder()
        return Recordings(root, campus, captures, { recorder }, clock).start(course).also { recorder.write(sound) }
    }

    /** The database made anew, empty; the recordings' folders and the copies in the Blob store are still here. */
    private fun makeDatabaseAnew() {
        db.close()
        openDatabase()
    }

    /** A dead recording of [ABC_SHA] and [DE_SHA] whose Capture went with its database; returns its folder's name. */
    private fun twoSegmentsWithoutCapture(): String {
        val lost = recordings.start(campus.addCourse("자료구조", CourseFields()))
        recorder.write("abc")
        recorder.rotate()
        recorder.write("de")
        makeDatabaseAnew()
        return lost
    }

    private fun whileNoCopyFits(block: () -> Unit) {
        val blobs = File(folder.root, "blobs")
        assertTrue(blobs.setWritable(false))
        try {
            block()
        } finally {
            blobs.setWritable(true)
        }
    }

    private fun journal(captureId: String) = File(root, "$captureId/recording.json")

    private fun journalTimeline(captureId: String): Timeline {
        val kept = wireJson.parseToJsonElement(journal(captureId).readText()).jsonObject
        return wireJson.decodeFromJsonElement(Timeline.serializer(), kept.getValue("timeline"))
    }

    private fun event(type: TimelineEventType, afterMs: Long, mediaPosMs: Long) = TimelineEvent(type, START_MONO + ms(afterMs), mediaPosMs)

    private fun ms(millis: Long) = millis * 1_000_000

    private inner class FakeClock : RecordingClock {
        var mono = START_MONO
        var wall = START_WALL

        fun advance(millis: Long) {
            mono += ms(millis)
            wall += millis
        }

        fun advanceNs(nanos: Long) {
            mono += nanos
            wall += nanos / 1_000_000
        }

        override fun monoNs(): Long = mono

        override fun wallMs(): Long = wall

        override fun bootId(): String = BOOT
    }

    /** Writes what the test says into the file it was given, and reports as MediaRecorder would. */
    private inner class FakeRecorder : SegmentRecorder {
        val calls = mutableListOf<String>()
        var startTakesNs = 0L
        var failStart: Exception? = null

        /** Thrown by a start that has written sound already. */
        var failOnceRunning: Exception? = null
        var beforeOpen: (File) -> Unit = {}

        /** Told each file after the journal has it. */
        var onceOpen: (File) -> Unit = {}
        var stopGate: CountDownLatch? = null
        val stopping = CountDownLatch(1)
        private lateinit var listener: SegmentRecorder.Listener
        private lateinit var next: () -> File
        private var current: File? = null

        override fun start(first: File, next: () -> File, listener: SegmentRecorder.Listener) {
            failStart?.let { throw it }
            calls += "start"
            this.listener = listener
            this.next = next
            clock.advanceNs(startTakesNs)
            first.writeBytes(ByteArray(0))
            current = first
            beforeOpen(first)
            listener.onSegmentOpened(first)
            onceOpen(first)
            failOnceRunning?.let {
                write("abc")
                throw it
            }
        }

        override fun pause() {
            calls += "pause"
        }

        override fun resume() {
            calls += "resume"
        }

        override fun stop() {
            calls += "stop"
            stopping.countDown()
            stopGate?.await()
            current?.let(listener::onSegmentClosed)
            current = null
        }

        fun write(text: String) = current!!.appendText(text)

        fun rotate() {
            val file = next()
            file.writeBytes(ByteArray(0))
            listener.onSegmentClosed(current!!)
            current = file
            listener.onSegmentOpened(file)
        }

        fun fail() {
            current = null
            listener.onError(IOException("the recorder stopped"))
        }
    }

    private companion object {
        const val BOOT = "42"
        const val START_MONO = 5_000_000_000_000L
        val START_WALL = Instant.parse("2026-03-02T00:00:00Z").toEpochMilli()
        const val ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val DE_SHA = "959a45d44e6fcf58361ed004681556fe50129f2109e817dec098c00c9e5d2578"
    }
}
