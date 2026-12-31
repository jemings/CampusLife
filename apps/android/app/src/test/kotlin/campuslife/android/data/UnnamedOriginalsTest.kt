package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.lectures.OpensAs
import campuslife.android.lectures.Thing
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
}
