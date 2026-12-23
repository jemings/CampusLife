package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.ui.ModelStore
import campuslife.wire.Material
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** "Hub의 자료" (#76 decision 2): the cached file Attachments, newest Capture first, each with what it opens. */
@RunWith(AndroidJUnit4::class)
class MaterialShelfTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ModelStore
    private lateinit var shelf: MaterialShelf
    private var rev = 0L

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        shelf = MaterialShelf(store.db)
    }

    @After
    fun close() = store.close()

    private fun put(entity: String, id: String, data: String) = store.db.cache().put(CachedRow(entity, id, ++rev, data))

    private fun capture(id: String, at: String) =
        put("capture", id, """{"id": "$id", "device_id": "$DEVICE", "created_at": "$at", "origin": {"type": "import"}}""")

    private fun attachment(id: String, capture: String, sha: String, role: String = "file", detected: String? = null, name: String? = null) =
        put(
            "attachment",
            id,
            """{"id": "$id", "capture_id": "$capture", "blob_sha256": "$sha", "role": "$role", "cloud_policy": "local_only"
               ${detected?.let { """, "detected_mime": "$it"""" }.orEmpty()}${name?.let { """, "original_filename": "$it"""" }.orEmpty()}}""",
        )

    private fun rendition(id: String, of: String, pdf: String, at: String = "2026-03-02T02:00:00.000Z") = put(
        "artifact",
        id,
        """{"id": "$id", "artifact_type": "rendition", "subject_ref": "blob:$of", "job_key": "${"33".repeat(32)}",
           "pipeline_version": "libreoffice-1_24.2", "input_hashes": ["$of"], "content_blob": "$pdf", "created_at": "$at"}""",
    )

    private fun listed(): List<MaterialShelf.Entry> = runBlocking { withTimeout(10_000) { shelf.observe().first() } }

    @Test
    fun `the cached file Attachments show newest Capture first, each with what it opens`() {
        capture(CAPTURE_1, "2026-03-01T01:00:00.000Z")
        capture(CAPTURE_2, "2026-03-02T01:00:00.000Z")
        capture(CAPTURE_3, "2026-03-03T01:00:00.000Z")
        attachment(ATTACHMENT_1, CAPTURE_1, SHA_1, detected = Material.PDF, name = "1주차.pdf")
        attachment(ATTACHMENT_2, CAPTURE_2, SHA_2, detected = DOCX, name = "과제 안내.docx")
        rendition(ARTIFACT, SHA_2, PDF_2)
        attachment(ATTACHMENT_3, CAPTURE_3, SHA_3, role = "photo", detected = "image/jpeg")
        attachment(ATTACHMENT_4, CAPTURE_3, SHA_4, detected = "text/plain", name = "메모.txt")
        attachment(ATTACHMENT_5, CAPTURE_3, SHA_5)

        val listed = listed()

        assertEquals(listOf(ATTACHMENT_4, ATTACHMENT_5, ATTACHMENT_2, ATTACHMENT_1), listed.map { it.attachment.id })
        assertEquals(Material.Unsupported, listed[0].material)
        assertEquals(Material.Identifying, listed[1].material)
        assertEquals(PDF_2, (listed[2].material as Material.Rendition).blob)
        assertEquals(Material.Original(SHA_1), listed[3].material)
        assertEquals(Instant.parse("2026-03-02T01:00:00.000Z"), listed[2].createdAt)
        assertEquals("과제 안내.docx", listed[2].attachment.originalFilename)
    }

    @Test
    fun `an Attachment whose Capture is not cached shows after the rest`() {
        capture(CAPTURE_1, "2026-03-01T01:00:00.000Z")
        attachment(ATTACHMENT_1, CAPTURE_1, SHA_1, detected = Material.PDF)
        attachment(ATTACHMENT_2, CAPTURE_2, SHA_2, detected = Material.PDF)

        val listed = listed()

        assertEquals(listOf(ATTACHMENT_1, ATTACHMENT_2), listed.map { it.attachment.id })
        assertEquals(null, listed[1].createdAt)
    }

    @Test
    fun `a row this build cannot read is left out, and the rest still show`() {
        capture(CAPTURE_1, "2026-03-01T01:00:00.000Z")
        attachment(ATTACHMENT_1, CAPTURE_1, SHA_1, detected = Material.PDF)
        put("attachment", ATTACHMENT_2, """{"id": "$ATTACHMENT_2", "blob_sha256": "$SHA_2"}""")
        attachment(ATTACHMENT_3, CAPTURE_1, SHA_3, detected = DOCX)
        put("artifact", ARTIFACT, """{"id": "$ARTIFACT", "artifact_type": "rendition", "subject_ref": "blob:$SHA_3"}""")

        val listed = listed()

        assertEquals(listOf(ATTACHMENT_1, ATTACHMENT_3), listed.map { it.attachment.id }.sorted())
        assertEquals(Material.NoRendition, listed.single { it.attachment.id == ATTACHMENT_3 }.material)
    }

    @Test
    fun `a time not in the contract's form leaves its Capture out and its rendition counted as none`() {
        capture(CAPTURE_1, "2026-03-01T01:00:00Z")
        attachment(ATTACHMENT_1, CAPTURE_1, SHA_1, detected = DOCX)
        rendition(ARTIFACT, SHA_1, PDF_2, at = "2026-03-02T02:00:00Z")

        val listed = listed().single()

        assertEquals(null, listed.createdAt)
        assertEquals(Material.NoRendition, listed.material)
    }

    @Test
    fun `a rendition that comes later shows on the shelf`() {
        capture(CAPTURE_1, "2026-03-01T01:00:00.000Z")
        attachment(ATTACHMENT_1, CAPTURE_1, SHA_1, detected = DOCX)
        assertEquals(Material.NoRendition, listed().single().material)

        rendition(ARTIFACT, SHA_1, PDF_2)

        val later = runBlocking { withTimeout(10_000) { shelf.observe().first { it.single().material is Material.Rendition } } }
        assertEquals(PDF_2, (later.single().material as Material.Rendition).blob)
    }

    /** #17 decision 14: handwriting holds the rendition it is on open, until all of it was erased. */
    @Test
    fun `the rendition with handwriting opens in place of a newer one without, and the newer again once it is erased`() {
        attachment(ATTACHMENT_1, CAPTURE_1, SHA_1, detected = DOCX)
        rendition(ARTIFACT, of = SHA_1, pdf = PDF_1, at = "2026-03-02T01:00:00.000Z")
        rendition(ARTIFACT_2, of = SHA_1, pdf = PDF_2, at = "2026-03-02T02:00:00.000Z")
        assertEquals(PDF_2, (listed().single().material as Material.Opens).blob)

        store.db.cache().put(HubRows.layer(1, PDF_1, 1, SHA_3))
        val written = runBlocking { withTimeout(10_000) { shelf.observe().first { (it.single().material as Material.Opens).blob != PDF_2 } } }
        assertEquals(PDF_1, (written.single().material as Material.Opens).blob)

        store.db.cache().put(HubRows.layer(1, PDF_1, 1, SHA_4, ink = false))
        assertEquals(PDF_2, (listed().single().material as Material.Opens).blob)
    }

    @Test
    fun `a cited Blob is named after the file it is, or any rendition of it was made from`() {
        attachment(ATTACHMENT_1, CAPTURE_1, SHA_1, detected = Material.PDF, name = "1주차.pdf")
        attachment(ATTACHMENT_2, CAPTURE_1, SHA_2, detected = DOCX, name = "과제.docx")
        rendition(ARTIFACT, of = SHA_2, pdf = PDF_1, at = "2026-03-02T01:00:00.000Z")
        rendition(ARTIFACT_2, of = SHA_2, pdf = PDF_2, at = "2026-03-02T02:00:00.000Z")

        assertEquals(MaterialShelf.Named("1주차.pdf", Material.PDF), shelf.named(SHA_1))
        assertEquals(MaterialShelf.Named("과제.docx", Material.PDF), shelf.named(PDF_2))
        assertEquals(MaterialShelf.Named("과제.docx", Material.PDF), shelf.named(PDF_1))
        assertEquals(MaterialShelf.Named("과제.docx", DOCX), shelf.named(SHA_2))
    }

    @Test
    fun `a cited Blob the cache does not know as a file has the type its Artifact gives, or none`() {
        put(
            "artifact",
            ARTIFACT,
            """{"id": "$ARTIFACT", "artifact_type": "web_snapshot", "subject_ref": "capture:$CAPTURE_1", "job_key": "${"33".repeat(32)}",
               "pipeline_version": "1", "input_hashes": [], "content_blob": "$SHA_3", "created_at": "2026-03-02T01:00:00.000Z",
               "fetched": {"final_url": "https://example.invalid/notice", "media_type": "text/html"}}""",
        )

        assertEquals(MaterialShelf.Named(null, "text/html"), shelf.named(SHA_3))
        assertEquals(MaterialShelf.Named(null, null), shelf.named(SHA_4))
    }

    @Test
    fun `a rendition is named by the rendition, not by an Artifact made from it`() {
        // The rendition's own extraction, which the Hub made before it could cite a page of it: its subject is blob:<rendition>.
        // Put first, with the smaller id, so it comes first in either order the query returns.
        put(
            "artifact",
            "00000000-0000-4000-8000-000000000030",
            """{"id": "00000000-0000-4000-8000-000000000030", "artifact_type": "extraction", "subject_ref": "blob:$PDF_2",
               "job_key": "${"34".repeat(32)}", "pipeline_version": "1", "input_hashes": ["$PDF_2"],
               "content_blob": "${"35".repeat(32)}", "created_at": "2026-03-02T03:00:00.000Z"}""",
        )
        attachment(ATTACHMENT_2, CAPTURE_1, SHA_2, detected = DOCX, name = "과제.docx")
        rendition(ARTIFACT, of = SHA_2, pdf = PDF_2)

        assertEquals(MaterialShelf.Named("과제.docx", Material.PDF), shelf.named(PDF_2))
    }

    @Test
    fun `a cited file is typed as the Hub detected it, before what it was shared as`() {
        put(
            "attachment",
            ATTACHMENT_1,
            """{"id": "$ATTACHMENT_1", "capture_id": "$CAPTURE_1", "blob_sha256": "$SHA_1", "role": "file", "cloud_policy": "local_only",
               "declared_mime": "application/octet-stream", "detected_mime": "${Material.PDF}", "original_filename": "1주차"}""",
        )

        assertEquals(MaterialShelf.Named("1주차", Material.PDF), shelf.named(SHA_1))
    }

    private companion object {
        const val DEVICE = "00000000-0000-4000-8000-000000000001"
        const val CAPTURE_1 = "00000000-0000-4000-8000-000000000011"
        const val CAPTURE_2 = "00000000-0000-4000-8000-000000000012"
        const val CAPTURE_3 = "00000000-0000-4000-8000-000000000013"
        const val ATTACHMENT_1 = "00000000-0000-4000-8000-000000000021"
        const val ATTACHMENT_2 = "00000000-0000-4000-8000-000000000022"
        const val ATTACHMENT_3 = "00000000-0000-4000-8000-000000000023"
        const val ATTACHMENT_4 = "00000000-0000-4000-8000-000000000024"
        const val ATTACHMENT_5 = "00000000-0000-4000-8000-000000000025"
        const val ARTIFACT = "00000000-0000-4000-8000-000000000031"
        const val ARTIFACT_2 = "00000000-0000-4000-8000-000000000032"
        const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        val SHA_1 = "11".repeat(32)
        val SHA_2 = "12".repeat(32)
        val SHA_3 = "13".repeat(32)
        val SHA_4 = "14".repeat(32)
        val SHA_5 = "15".repeat(32)
        val PDF_1 = "30".repeat(32)
        val PDF_2 = "31".repeat(32)
    }
}
