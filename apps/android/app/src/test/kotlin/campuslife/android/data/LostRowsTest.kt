package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * SQLite takes a -wal up to the first frame whose checksum is wrong and raises nothing: the rows after it are gone, and the
 * database reads whole. The originals of such rows are all there is of what they were of (D50).
 */
@RunWith(AndroidJUnit4::class)
class LostRowsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()

    /** Photos whose rows are in the -wal alone, as a process that dies leaves them: the files of the store by their names. */
    private fun leftByADeadProcess(before: Phone.() -> Unit = {}): Map<String, ByteArray> {
        Phone(folder.root, time).use { phone ->
            phone.owner.identity()
            phone.before()
            phone.db.query("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            repeat(PHOTOS) { phone.photo("사진 $it") }
            return store().listFiles().orEmpty().filterNot { it.name.endsWith("-shm") }.associate { it.name to it.readBytes() }
        }
    }

    private fun store() = File(folder.root, AppGraph.STORE)

    /** The next start over [files]; the app looks every day of ten weeks. Returns how many Captures there still are. */
    private fun startOver(files: Map<String, ByteArray>): Int {
        for (file in store().listFiles().orEmpty()) file.delete()
        for ((name, bytes) in files) File(store(), name).writeBytes(bytes)
        Phone(folder.root, time).use { phone ->
            repeat(70) {
                phone.owner.look()
                time.pass(Duration.ofDays(1))
            }
            assertEquals("a database that lost rows silently was told of", emptyList<StoreFolder.Damaged>(), phone.store.damaged())
            return phone.db.cache().rowsOf("capture").size
        }
    }

    private fun originals(): Set<String> = File(folder.root, AppGraph.BLOBS).listFiles().orEmpty().map { it.readText() }.toSet()

    private fun everyPhoto() = (0 until PHOTOS).map { "사진 $it" }.toSet()

    @Test
    fun `a bit flipped in the -wal costs no original`() {
        val left = leftByADeadProcess()
        val wal = left.getValue(WAL)
        for (frame in listOf(0, 1, frames(wal) / 2, frames(wal) - 1)) {
            val flipped = wal.copyOf()
            val at = WAL_HEADER + frame * FRAME + FRAME_HEADER + 100
            flipped[at] = (flipped[at].toInt() xor 1).toByte()

            val captures = startOver(left + (WAL to flipped))

            assertTrue("frame $frame lost no row, so this shows nothing", captures < PHOTOS)
            assertEquals("frame $frame", everyPhoto(), originals())
        }
    }

    @Test
    fun `a -wal cut short, or gone, costs no original`() {
        val left = leftByADeadProcess()
        val wal = left.getValue(WAL)
        for (end in listOf(0, WAL_HEADER, WAL_HEADER + FRAME + 7, wal.size / 2, wal.size - 1)) {
            assertTrue("$end", startOver(left + (WAL to wal.copyOf(end))) < PHOTOS)
            assertEquals("cut at $end", everyPhoto(), originals())
        }

        assertEquals(0, startOver(left - WAL))
        assertEquals(everyPhoto(), originals())
    }

    /** What the purge wrote down comes back as what took it away is lost; the same bytes captured since are another original. */
    @Test
    fun `an original purged and captured again stays when the rows of the new one are lost`() {
        val left = leftByADeadProcess {
            photo("사진 0")
            val sha256 = files.all().single()
            assertTrue(files.file(sha256).setLastModified(1_000_000_000_000))
            files.failing = sha256
            owner.purge(sha256)
            files.failing = null
        }

        assertEquals("the Capture of the purged photo is not the only one", 1, startOver(left - WAL))
        assertEquals(everyPhoto(), originals())
    }

    private fun frames(wal: ByteArray): Int = (wal.size - WAL_HEADER) / FRAME

    private fun Phone.photo(content: String): String {
        val photo = Captures.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
        return captures.capture(Origin(OriginType.CAMERA), listOf(Captures.Incoming({ content.byteInputStream() }, photo)))
    }

    private companion object {
        /** Few enough that the platform, which moves a -wal of a hundred pages into the database, has not begun to. */
        const val PHOTOS = 6
        const val WAL = "owner.db-wal"
        const val WAL_HEADER = 32
        const val FRAME_HEADER = 24
        const val FRAME = FRAME_HEADER + 4096
    }
}
