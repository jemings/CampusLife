package campuslife.android.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.BlobEvent
import campuslife.android.data.BlobFiles
import campuslife.android.data.HubCopies
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.SyncStore
import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureCommit
import campuslife.wire.CloudPolicy
import campuslife.wire.CommitCapture
import campuslife.wire.MutationSerializer
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.wireJson
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Decision 14: what is shared, or picked in the system file picker, becomes one Capture. */
@RunWith(AndroidJUnit4::class)
class SharesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = Clock.fixed(Instant.parse("2026-03-02T01:00:00.123Z"), ZoneOffset.UTC)
    private val origin = Origin(OriginType.SHARE, app = "com.example.mail")
    private lateinit var db: CampusLifeDatabase
    private lateinit var sync: SyncStore
    private lateinit var shares: Shares

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        val files = BlobFiles(folder.newFolder("blobs"))
        sync = SyncStore(db, files, clock, HubCopies(folder.newFolder(), clock))
        shares = Shares(CaptureOutbox(db, files, clock))
    }

    @After
    fun close() = db.close()

    @Test
    fun `a single URL shared is the capture's url, with no file`() {
        val id = shares.keep(origin, "  https://example.invalid/notice?id=7\n", emptyList())

        val capture = sent().single()
        assertEquals(id, capture.id)
        assertEquals(origin, capture.origin)
        assertEquals("https://example.invalid/notice?id=7", capture.url)
        assertEquals(emptyList<Any>(), capture.attachments)
        assertNull(capture.userNote)
    }

    @Test
    fun `any other text is a text file of its UTF-8 bytes, local only, not a note`() {
        val text = "내일 3교시 휴강입니다 https://example.invalid/notice"

        shares.keep(origin, text, emptyList())

        val capture = sent().single()
        assertNull(capture.url)
        assertNull(capture.userNote)
        val file = capture.attachments.single()
        assertEquals(AttachmentRole.TEXT, file.role)
        assertEquals(sha256(text.toByteArray(Charsets.UTF_8)), file.blobSha256)
        assertEquals("text/plain", file.declaredMime)
        assertEquals(CloudPolicy.LOCAL_ONLY, file.cloudPolicy)
        assertNull(file.seq)
    }

    @Test
    fun `two URLs, a URL of another scheme, or a URL with a space in it, is text`() {
        for (text in listOf("https://a.example.invalid https://b.example.invalid", "ftp://example.invalid/a", "https://example.invalid/a b")) {
            shares.keep(origin, text, emptyList())
        }

        val captures = sent()
        assertEquals(3, captures.size)
        for (capture in captures) {
            assertNull(capture.url)
            assertEquals(listOf(AttachmentRole.TEXT), capture.attachments.map { it.role })
        }
    }

    @Test
    fun `shared files are files of one capture, with their names, and only types that are types`() {
        shares.keep(
            origin,
            null,
            listOf(
                Shares.Shared({ "abc".byteInputStream() }, "강의자료.pdf", "Application/PDF"),
                Shares.Shared({ "de".byteInputStream() }, null, "*/*"),
                Shares.Shared({ "f".byteInputStream() }, "", null),
            ),
        )

        val files = sent().single().attachments
        assertEquals(listOf(AttachmentRole.FILE, AttachmentRole.FILE, AttachmentRole.FILE), files.map { it.role })
        assertEquals(listOf("강의자료.pdf", null, null), files.map { it.originalFilename })
        assertEquals(listOf("application/pdf", null, null), files.map { it.declaredMime })
        assertEquals(listOf(CloudPolicy.LOCAL_ONLY), files.map { it.cloudPolicy }.distinct())
    }

    @Test
    fun `text shared with files goes in the same capture, after them, and a URL with files is the url`() {
        shares.keep(origin, "슬라이드 보냅니다", listOf(Shares.Shared({ "abc".byteInputStream() }, "a.pdf", "application/pdf")))
        shares.keep(origin, "https://example.invalid/a", listOf(Shares.Shared({ "de".byteInputStream() }, "b.pdf", "application/pdf")))

        val (withText, withUrl) = sent()
        assertEquals(listOf(AttachmentRole.FILE, AttachmentRole.TEXT), withText.attachments.map { it.role })
        assertNull(withText.url)
        assertEquals(listOf(AttachmentRole.FILE), withUrl.attachments.map { it.role })
        assertEquals("https://example.invalid/a", withUrl.url)
    }

    @Test
    fun `nothing shared, or blank text alone, is no capture`() {
        assertNull(shares.keep(origin, null, emptyList()))
        assertNull(shares.keep(origin, " \n\t", emptyList()))

        assertEquals(emptyList<CaptureCommit>(), sent())
    }

    /** The captures a pass sends, once every Blob is stored. */
    private fun sent(): List<CaptureCommit> {
        for (upload in sync.uploads()) {
            sync.onUpload(upload.sha256, BlobEvent.SESSION_OPENED)
            sync.onUpload(upload.sha256, BlobEvent.HUB_HAS_BLOB)
        }
        return sync.nextBatch().map { (wireJson.decodeFromString(MutationSerializer, it.body) as CommitCapture).capture }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
