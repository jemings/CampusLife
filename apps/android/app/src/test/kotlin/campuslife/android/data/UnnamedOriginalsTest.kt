package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.lectures.OpensAs
import campuslife.android.lectures.Thing
import campuslife.android.record.mpeg4
import campuslife.android.record.unfinished
import campuslife.android.ui.MaterialsModel
import campuslife.android.ui.Original
import campuslife.android.ui.saveRequestOf
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Of an original with no row only its bytes are left, and they say what it opens as. */
@RunWith(AndroidJUnit4::class)
class UnnamedOriginalsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val db = memoryDatabase()

    @After
    fun close() = db.close()

    private fun original(at: Int, bytes: ByteArray, stored: String): String = "%02x".format(at).repeat(32).also {
        File(folder.root, it).apply { writeBytes(bytes) }.setLastModified(Instant.parse(stored).toEpochMilli())
    }

    @Test
    fun `each is told by its bytes and when it was stored, the last first, and one a row names is not among them`() {
        val pdf = original(0x11, "%PDF-1.7 강의".toByteArray(), "2026-03-02T01:00:00Z")
        val text = original(0x22, "내일 휴강".toByteArray(), "2026-03-03T01:00:00Z")
        val unknown = original(0x33, byteArrayOf(0, 1, 2, 3, -1), "2026-03-01T01:00:00Z")
        val named = original(0x44, "이름 있음".toByteArray(), "2026-03-04T01:00:00Z")
        db.cache().put(HubRows.attachment(1, 2, named, "file"))
        val files = BlobFiles(folder.root)

        val listed = runBlocking { withTimeout(10_000) { UnnamedOriginals(ownerOf(db, files), files).observe().first() } }.listed.map { it as Thing.File }

        assertEquals(listOf(text to OpensAs.TEXT, pdf to OpensAs.PAGES, unknown to null), listed.map { it.entry.attachment.blobSha256 to it.opens })
        assertEquals("2026-03-02 10.00 11111111", listed[1].entry.attachment.originalFilename!!.substringBefore(".pdf"))
        assertEquals("application/octet-stream", listed[2].entry.attachment.detectedMime)
    }

    private fun only(bytes: ByteArray): Thing.File {
        File(folder.root, SOUND).writeBytes(bytes)
        val files = BlobFiles(folder.root)
        return runBlocking { withTimeout(10_000) { UnnamedOriginals(ownerOf(db, files), files).observe().first() } }.listed.single() as Thing.File
    }

    /** The Hub's rule calls it application/mp4, as it has no name to tell by; its tracks do. */
    @Test
    fun `a recording of the app's own is a sound, and leaves as one`() {
        val recording = only(mpeg4("soun"))

        assertEquals(OpensAs.SOUND, recording.opens)
        assertEquals("audio/mp4", saveRequestOf(MaterialsModel.Subject.Shelved(recording.entry), "").mime)
        assertEquals(".m4a", saveRequestOf(MaterialsModel.Subject.Shelved(recording.entry), "").name.takeLast(4))
        assertEquals(listOf("audio/mp4"), Original.of(recording.entry).types)
    }

    @Test
    fun `an MPEG-4 file with pictures, or whose tracks were never written, plays as no sound`() {
        for (bytes in listOf(mpeg4("vide", "soun"), mpeg4("vide"), unfinished())) {
            assertEquals(null to listOf("application/mp4"), only(bytes).let { it.opens to Original.of(it.entry).types })
        }
    }

    private companion object {
        val SOUND = "77".repeat(32)
    }
}
