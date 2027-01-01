package campuslife.android.capture

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.campus.Campus
import campuslife.android.data.BlobFiles
import campuslife.android.data.Phone
import campuslife.android.data.PhoneTime
import campuslife.android.data.commits
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureLink
import campuslife.wire.CapturedAtPrecision
import campuslife.wire.CloudPolicy
import campuslife.wire.CommitAttachment
import campuslife.wire.CourseFields
import campuslife.wire.OriginType
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** A photo is deleted where the camera wrote it only once it is stored: until then it is the only one there is. */
@RunWith(AndroidJUnit4::class)
class PhotosTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()
    private lateinit var phone: Phone
    private lateinit var photos: Photos
    private lateinit var recordings: Recordings

    private val camera get() = File(phone.folder, "photos")

    @Before
    fun open() {
        phone = Phone(folder.root, time)
        photos = photosOf(phone)
    }

    @After
    fun close() = phone.close()

    /** Another process over the same files. */
    private fun startAgain() {
        phone.close()
        open()
    }

    private fun photosOf(phone: Phone): Photos {
        val clock = object : RecordingClock {
            override fun monoNs(): Long = time.elapsedMs * 1_000_000

            override fun wallMs(): Long = time.now.toEpochMilli()

            override fun bootId(): String = "a boot"
        }
        recordings = Recordings(File(phone.folder, "recordings"), Campus(phone.items), phone.captures, { OneSegment }, clock)
        return Photos(phone.captures, recordings, clock, File(phone.folder, "photos"))
    }

    private fun course(policy: CloudPolicy): String = Campus(phone.items).addCourse("자료구조", CourseFields(defaultCloudPolicy = policy))

    /** What CameraX writes beside the file it was given, and renames to it once it is done. */
    private fun halfway(shot: Photos.Shot, bytes: ByteArray): File =
        File(shot.file.parentFile, "CameraX${UUID.randomUUID()}.jpg").apply { writeBytes(bytes) }

    private fun stored(photo: CommitAttachment): List<Byte> = File(phone.blobs, photo.blobSha256).readBytes().toList()

    private fun left(): List<File> = camera.walk().filter { it.isFile }.toList()

    private fun shoot(picture: String): Photos.Shot = photos.shutter().also { it.file.writeText(picture) }

    private fun full() = phone.db.openHelper.writableDatabase
        .execSQL("CREATE TRIGGER disk_full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END")

    private fun room() = phone.db.openHelper.writableDatabase.execSQL("DROP TRIGGER disk_full")

    /** What each photo stored shows. */
    private fun kept(): List<String> = phone.db.commits().map { File(phone.blobs, it.attachments.single().blobSha256).readText() }

    @Test
    fun `a photo that was not stored stays, and the next start takes it in as it was taken`() {
        val taken = time.now
        full()
        assertThrows(Exception::class.java) { photos.keep(shoot("칠판")) }
        assertEquals(listOf("칠판"), left().map { it.readText() })

        time.pass(Duration.ofHours(1))
        room()
        startAgain()
        photos.recover()

        val commit = phone.db.commits().single()
        assertEquals(OriginType.CAMERA, commit.origin.type)
        assertEquals(taken, commit.createdAt)
        val photo = commit.attachments.single()
        assertEquals(listOf(taken, CapturedAtPrecision.EXACT, CloudPolicy.LOCAL_ONLY), listOf(photo.capturedAt, photo.capturedAtPrecision, photo.cloudPolicy))
        assertEquals(listOf("칠판"), kept())
        assertEquals("the photo is there twice", 0, camera.list().orEmpty().size)
    }

    /** A deletion for good asks it (D53): the rows of the photo are gone after, and the next start would take it in as a new one. */
    @Test
    fun `what is left of a photo to be deleted goes, and no other photo`() {
        val shots = listOf("칠판", "다른 칠판").map(::shoot)
        startAgain()
        val going = shoot("칠판")
        val gone = BlobFiles.sha256Of(shots.first().file)

        photos.forget(setOf(gone))

        assertEquals("the one not stored yet and the other one", setOf(shots.last().file, going.file), left().toSet())
    }

    @Test
    fun `a photo that cannot be deleted from its folder is said not to be`() {
        val left = shoot("칠판")
        startAgain()
        assertTrue(left.file.parentFile!!.setWritable(false))

        try {
            assertThrows(IOException::class.java) { photos.forget(setOf(BlobFiles.sha256Of(left.file))) }
        } finally {
            left.file.parentFile!!.setWritable(true)
        }
    }

    @Test
    fun `a photo stored right before the process died is not taken in again`() {
        val shot = shoot("칠판")
        val written = shot.file.readBytes()
        photos.keep(shot)
        shot.file.apply { parentFile!!.mkdirs() }.writeBytes(written)

        startAgain()
        photos.recover()

        assertEquals(listOf("칠판"), kept())
        assertFalse(shot.file.exists())
    }

    @Test
    fun `a photo on its way is left to who takes it, and is taken in once that failed`() {
        val shot = shoot("칠판")

        photos.recover()
        assertTrue(shot.file.exists())
        assertEquals(emptyList<String>(), kept())

        full()
        assertThrows(Exception::class.java) { photos.keep(shot) }
        room()
        photos.recover()
        assertEquals(listOf("칠판"), kept())
    }

    @Test
    fun `a photo that cannot be taken in stays and holds up no other`() {
        val (first, second) = List(2) { time.pass(Duration.ofSeconds(1)); shoot("칠판 $it") }
        startAgain()
        // The first is not to be read this time.
        first.file.delete()
        assertTrue(first.file.mkdir())

        assertThrows(Exception::class.java) { photos.recover() }

        assertEquals(listOf("칠판 1"), kept())
        assertTrue(first.file.exists())
        assertFalse(second.file.exists())
    }

    /** Its course may forbid what a photo of no course may do (D8), and the photo is of the lecture it was taken in. */
    @Test
    fun `a photo of a recording taken in after the process died has the policy and the lecture of it`() {
        for (policy in listOf(CloudPolicy.BLOCKED, CloudPolicy.CLOUD_ALLOWED)) {
            val recording = recordings.start(course(policy))
            val session = phone.captures.links(recording)
            shoot("칠판")
            startAgain()
            recordings.recover()

            photos.recover()

            val commit = phone.db.commits().single { it.origin.type == OriginType.CAMERA && it.attachments.single().cloudPolicy == policy }
            assertEquals(1, session.size)
            assertEquals(session, commit.links)
            assertEquals(emptyList<File>(), left())
        }
    }

    /** The database was lost, and what the recording was of with it. */
    @Test
    fun `a photo of a recording whose Capture is gone keeps the policy of it`() {
        recordings.start(course(CloudPolicy.BLOCKED))
        shoot("칠판")
        phone.close()
        assertTrue(File(phone.folder, AppGraph.STORE).deleteRecursively() && File(phone.folder, "${AppGraph.STORE}-made").delete())
        open()

        photos.recover()

        val commit = phone.db.commits().single()
        assertEquals(emptyList<CaptureLink>(), commit.links)
        assertEquals(CloudPolicy.BLOCKED, commit.attachments.single().cloudPolicy)
    }

    @Test
    fun `a photo of a recording whose policy this app does not know is blocked`() {
        recordings.start(course(CloudPolicy.CLOUD_ALLOWED))
        val shot = shoot("칠판").file.parentFile!!
        assertTrue(shot.renameTo(File(shot.path.replace("cloud_allowed", "cloud_later"))))
        startAgain()

        photos.recover()

        assertEquals(CloudPolicy.BLOCKED, phone.db.commits().single { it.origin.type == OriginType.CAMERA }.attachments.single().cloudPolicy)
    }

    /** CameraX writes a file of its own first, and the process may die before it gives it the name it was asked for. */
    @Test
    fun `a whole picture under the name CameraX gave it is taken in as the photo it is`() {
        val taken = time.now
        halfway(photos.shutter(), JPEG)
        time.pass(Duration.ofHours(1))
        startAgain()

        photos.recover()

        val commit = phone.db.commits().single()
        assertEquals(taken, commit.createdAt)
        assertArrayEquals(JPEG, File(phone.blobs, commit.attachments.single().blobSha256).readBytes())
        assertEquals("it is there twice", emptyList<String>(), camera.list().orEmpty().toList())
    }

    /** CameraX writes the file anew to put its EXIF data in, so the process may die with a part of the picture there. */
    @Test
    fun `what may hold a picture is taken in, and only what surely holds none goes`() {
        val pictures = listOf(JPEG.copyOf(JPEG.size - 1), ByteArray(100))
        for (bytes in pictures + listOf(JPEG.copyOf(20), byteArrayOf())) {
            time.pass(Duration.ofSeconds(1))
            halfway(photos.shutter(), bytes)
        }
        startAgain()

        photos.recover()

        assertEquals(pictures.map(ByteArray::toList), phone.db.commits().map { stored(it.attachments.single()) })
        assertEquals(emptyList<String>(), camera.list().orEmpty().toList())
    }

    @Test
    fun `two files of a shot are both kept only if their bytes differ`() {
        val part = JPEG.copyOf(JPEG.size - 1)
        val asLong = part + 0
        fun shotOfTwo(other: ByteArray): Photos.Shot {
            time.pass(Duration.ofSeconds(1))
            return photos.shutter().also {
                it.file.writeBytes(JPEG)
                halfway(it, other)
            }
        }
        for (other in listOf(JPEG, part, asLong)) shotOfTwo(other)
        startAgain()
        photos.recover()
        photos.keep(shotOfTwo(part))
        recordings.start(course(CloudPolicy.BLOCKED))
        photos.keep(shotOfTwo(part))
        recordings.stop()

        val both = listOf(JPEG.toList(), part.toList())
        val shots = phone.db.commits().map { commit -> commit.attachments.filter { it.role == AttachmentRole.PHOTO }.map(::stored) }
        assertEquals(listOf(listOf(JPEG.toList()), both, listOf(JPEG.toList(), asLong.toList()), both, both), shots)
        assertEquals(emptyList<String>(), camera.list().orEmpty().toList())
    }

    /** The camera said that it wrote the photo, and its bytes did not reach the disk. */
    @Test
    fun `a photo of which nothing was written is not said to be kept`() {
        for (course in listOf(null, course(CloudPolicy.BLOCKED))) {
            course?.let(recordings::start)
            val shot = photos.shutter().also { it.file.writeBytes(byteArrayOf()) }

            assertThrows(IllegalStateException::class.java) { photos.keep(shot) }
            assertFalse(photos.missed(shot))
        }

        assertEquals(emptyList<String>(), kept())
        assertEquals(emptyList<String>(), camera.list().orEmpty().toList())
    }

    @Test
    fun `a shot the camera wrote nothing for leaves nothing, and one it left a picture of keeps it`() {
        assertFalse(photos.missed(photos.shutter()))
        assertEquals(emptyList<String>(), camera.list().orEmpty().toList())

        val cut = photos.shutter()
        halfway(cut, JPEG.copyOf(20))
        assertFalse(photos.missed(cut))

        val whole = photos.shutter()
        halfway(whole, JPEG)
        assertTrue(photos.missed(whole))
        photos.recover()

        assertEquals(1, kept().size)
        assertEquals(emptyList<String>(), camera.list().orEmpty().toList())
    }

    @Test
    fun `a file that is no photo of the app stays as it is`() {
        camera.mkdirs()
        val other = File(camera, "칠판.jpg").apply { writeText("남의 사진") }

        photos.recover()

        assertEquals("남의 사진", other.readText())
        assertEquals(emptyList<String>(), kept())
    }

    /** One segment with something in it, as a recording that holds none is dropped. */
    private object OneSegment : SegmentRecorder {
        override fun start(first: File, next: () -> File, listener: SegmentRecorder.Listener) {
            first.writeText("강의")
            listener.onSegmentOpened(first)
        }

        override fun pause() = Unit

        override fun resume() = Unit

        override fun stop() = Unit
    }

    private companion object {
        val JPEG = JpegTest.JPEG
    }
}
