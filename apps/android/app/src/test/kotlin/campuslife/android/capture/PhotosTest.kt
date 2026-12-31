package campuslife.android.capture

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.campus.Campus
import campuslife.android.data.Phone
import campuslife.android.data.PhoneTime
import campuslife.android.data.commits
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.wire.CapturedAtPrecision
import campuslife.wire.CloudPolicy
import campuslife.wire.OriginType
import java.io.File
import java.time.Duration
import org.junit.After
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
        val recordings = Recordings(File(phone.folder, "recordings"), Campus(phone.items), phone.captures, { error("nothing records") }, clock)
        return Photos(phone.captures, recordings, clock, File(phone.folder, "photos"))
    }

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
        assertEquals(listOf("칠판"), camera.listFiles().orEmpty().map { it.readText() })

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

    @Test
    fun `a photo stored right before the process died is not taken in again`() {
        val shot = shoot("칠판")
        val written = shot.file.readBytes()
        photos.keep(shot)
        shot.file.writeBytes(written)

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

    @Test
    fun `a file that is no photo of the app stays as it is`() {
        camera.mkdirs()
        val other = File(camera, "칠판.jpg").apply { writeText("남의 사진") }

        photos.recover()

        assertEquals("남의 사진", other.readText())
        assertEquals(emptyList<String>(), kept())
    }
}
