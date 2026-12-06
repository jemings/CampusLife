package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.SyncStoreTest.MovingClock
import campuslife.android.sync.FakeHub
import campuslife.android.sync.HubClient
import campuslife.android.sync.LARGE_BLOB_BYTES
import campuslife.android.sync.MaterialFiles
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.ModelStore
import campuslife.wire.Locator
import campuslife.wire.Snapshot
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * A web snapshot's text as an Inbox card cites it (#76 PR3 decision 2): the current extraction Artifact of the snapshot
 * Blob, its body fetched through MaterialFiles, the cited block or the head, within the cap.
 */
@RunWith(AndroidJUnit4::class)
class ExcerptsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ModelStore
    private val hub = FakeHub()
    private var metered = false
    private var rev = 0L

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        hub.stored[SNAPSHOT] = PAGE
    }

    @After
    fun close() = store.close()

    private fun materials(largeBytes: Long = LARGE_BLOB_BYTES) = MaterialFiles(
        BlobFiles(File(folder.root, "blobs")),
        HubCopies(File(folder.root, "hub-copies"), MovingClock(Instant.parse("2026-03-02T01:00:00.000Z"))) { Long.MAX_VALUE },
        { HubClient(URL, hub.hubId, FakeHub.TOKEN, OkHttpClient.Builder().addInterceptor(hub).build()) },
        metered = { metered },
        largeBytes = largeBytes,
    )

    private fun excerpts(materials: MaterialFiles = materials()) = Excerpts(store.db, materials::open)

    private fun cached(json: String) {
        val id = Regex("\"id\":\"([^\"]+)\"").find(json)!!.groupValues[1]
        store.db.cache().put(CachedRow("artifact", id, ++rev, json))
    }

    /** The web_snapshot Artifact of [SNAPSHOT], and an extraction of it whose body is [body], recorded at [at]. */
    private fun extracted(body: ByteArray, at: String = "2026-03-02T01:00:01.000Z", id: String = EXTRACTION_ID): String {
        val sha = FakeHub.digestOf(body)
        hub.stored[sha] = body
        cached(artifact(SNAPSHOT_ID, "web_snapshot", "capture:$CAPTURE", SNAPSHOT, "2026-03-02T01:00:00.000Z", fetched = true))
        cached(artifact(id, "extraction", "blob:$SNAPSHOT", sha, at))
        return sha
    }

    private fun excerpt(ask: Excerpts.Ask, of: Excerpts = excerpts()): Excerpt = runBlocking { of.of(ask).last() }

    private val head = Excerpts.Ask(SNAPSHOT, null)

    @Test
    fun `a web snapshot's excerpt is the head of its current extraction, fetched from the Hub`() {
        val older = body(block("예전 공지 본문", listOf(), 0))
        val olderSha = FakeHub.digestOf(older)
        hub.stored[olderSha] = older
        cached(artifact(OLDER_ID, "extraction", "blob:$SNAPSHOT", olderSha, "2026-03-01T01:00:01.000Z"))
        val body = extracted(body(block("2026 장학금 공지", listOf(), 0, "heading"), block("신청은 3월 16일까지입니다.", listOf("2026 장학금 공지"), 0)))

        val excerpt = excerpt(head)

        assertEquals(Excerpt.Shown("2026 장학금 공지\n신청은 3월 16일까지입니다.", cut = false), excerpt)
        assertEquals(1, hub.asked("GET", "/v1/blobs/$body").size)
        assertTrue(hub.asked("GET", "/v1/blobs/$SNAPSHOT").isEmpty())
        assertTrue(hub.asked("GET", "/v1/blobs/$olderSha").isEmpty())
    }

    @Test
    fun `a doc_path on a snapshot shows the block it names`() {
        extracted(
            body(
                block("2026 장학금 공지", listOf(), 0, "heading"),
                block("첫 문단", listOf("2026 장학금 공지"), 0),
                block("제출 서류는 성적증명서입니다.", listOf("2026 장학금 공지", "제출 서류"), 1),
            ),
        )

        val excerpt = excerpt(Excerpts.Ask(SNAPSHOT, docPath(listOf("2026 장학금 공지", "제출 서류"), 1)))

        assertEquals(Excerpt.Shown("제출 서류는 성적증명서입니다.", cut = false), excerpt)
    }

    @Test
    fun `a doc_path no block of the extraction names shows the head`() {
        extracted(body(block("머리 문단", listOf(), 0), block("둘째 문단", listOf(), 1)))

        val excerpt = excerpt(Excerpts.Ask(SNAPSHOT, docPath(listOf("없는 제목"), 7)))

        assertEquals(Excerpt.Shown("머리 문단\n둘째 문단", cut = false, missed = true), excerpt)
    }

    @Test
    fun `a long text shows only up to the cap, and says it was cut`() {
        val long = "가나다라마바사아자차".repeat(Excerpts.CHARS)
        extracted(body(block(long, listOf(), 0), block("뒤 문단", listOf(), 1)))

        val excerpt = excerpt(head) as Excerpt.Shown

        assertEquals(long.take(Excerpts.CHARS), excerpt.text)
        assertTrue(excerpt.cut)
    }

    @Test
    fun `a cited block longer than the cap shows only up to the cap`() {
        val long = "제출 서류 안내 ".repeat(Excerpts.CHARS)
        extracted(body(block("머리", listOf(), 0), block(long, listOf("서류"), 0)))

        val excerpt = excerpt(Excerpts.Ask(SNAPSHOT, docPath(listOf("서류"), 0))) as Excerpt.Shown

        assertEquals(long.take(Excerpts.CHARS), excerpt.text)
        assertTrue(excerpt.cut)
    }

    @Test
    fun `offline says why, and nothing is shown`() {
        extracted(body(block("본문", listOf(), 0)))
        hub.once({ true }, FakeHub.cut)

        assertEquals(Excerpt.Unavailable(Reason.OFFLINE), excerpt(head))
    }

    @Test
    fun `bytes that do not hash to the body's sha256 are damaged and never shown`() {
        val sha = extracted(body(block("본문", listOf(), 0)))
        hub.stored[sha] = body(block("바뀐 본문", listOf(), 0))

        assertEquals(Excerpt.Unavailable(Reason.DAMAGED), excerpt(head))
    }

    @Test
    fun `a body that is not an extraction's text shows nothing`() {
        extracted("<html><body>본문</body></html>".toByteArray())

        assertEquals(Excerpt.None, excerpt(head))
    }

    @Test
    fun `a snapshot not extracted yet shows nothing, and nothing is fetched`() {
        cached(artifact(SNAPSHOT_ID, "web_snapshot", "capture:$CAPTURE", SNAPSHOT, "2026-03-02T01:00:00.000Z", fetched = true))

        assertEquals(Excerpt.None, excerpt(head))
        assertTrue(hub.requests.isEmpty())
    }

    @Test
    fun `a large body over a metered network is not fetched until the user says yes`() {
        extracted(body(block("본문", listOf(), 0)))
        metered = true
        val of = excerpts(materials(largeBytes = 10))

        val seen = runBlocking { of.of(head).toList() }

        assertTrue(seen.last() is Excerpt.Large)
        assertEquals(null, of.kept(head))
        assertEquals(Excerpt.Shown("본문", cut = false), runBlocking { of.of(head, large = true).last() })
    }

    @Test
    fun `web_snapshot and doc_path on a snapshot have an excerpt, no other kind or document does`() {
        val snapshots = mapOf(SNAPSHOT to Snapshot("https://example.invalid/notice", "text/html", Instant.parse("2026-03-02T01:00:00Z")))
        val onPage = docPath(listOf("제목"), 2)

        assertEquals(Excerpts.Ask(SNAPSHOT, null), Excerpts.ask(Locator.WebSnapshot(1, SNAPSHOT, "https://example.invalid/notice", "s2"), snapshots))
        assertEquals(Excerpts.Ask(SNAPSHOT, onPage), Excerpts.ask(onPage, snapshots))
        assertNull(Excerpts.ask(Locator.DocPath(1, OTHER, listOf("제목"), 2), snapshots))
        assertNull(Excerpts.ask(Locator.PdfPage(1, SNAPSHOT, 1), snapshots))
        assertNull(Excerpts.ask(Locator.Document(1, SNAPSHOT), snapshots))
    }

    @Test
    fun `a cited block past the bytes read shows the head`() {
        val filler = "가".repeat(200_000)
        extracted(
            body(
                block("머리 문단", listOf(), 0),
                block(filler, listOf("본문"), 0),
                block(filler, listOf("본문"), 1),
                block("인용한 문단", listOf("끝"), 0),
            ),
        )

        val excerpt = excerpt(Excerpts.Ask(SNAPSHOT, docPath(listOf("끝"), 0))) as Excerpt.Shown

        assertTrue(excerpt.text.startsWith("머리 문단\n"))
        assertTrue(excerpt.cut)
        assertTrue(excerpt.missed)
    }

    @Test
    fun `a cut never splits a surrogate pair`() {
        val long = "가".repeat(Excerpts.CHARS - 1) + "😀" + "나".repeat(10)
        extracted(body(block(long, listOf(), 0)))

        val excerpt = excerpt(head) as Excerpt.Shown

        assertEquals("가".repeat(Excerpts.CHARS - 1), excerpt.text)
        assertTrue(excerpt.cut)
    }

    @Test
    fun `a cut never splits a grapheme`() {
        val family = "👨\u200D👩\u200D👧"
        val long = "가".repeat(Excerpts.CHARS - 3) + family + "나".repeat(10)
        extracted(body(block(long, listOf(), 0)))

        val excerpt = excerpt(head) as Excerpt.Shown

        assertEquals("가".repeat(Excerpts.CHARS - 3), excerpt.text)
        assertTrue(excerpt.cut)
    }

    @Test
    fun `a body whose bytes are not UTF-8 shows nothing`() {
        val good = body(block("본문", listOf(), 0))
        val at = good.indexOfFirst { it == 0xEB.toByte() } // the first byte of 본 (EB B3 B8); every byte before it is ASCII
        val bad = good.copyOf().also { it[at] = 0xFF.toByte() }
        extracted(bad)

        assertEquals(Excerpt.None, excerpt(head))
    }

    @Test
    fun `an excerpt is read once for its extraction, and again only for a newer one`() {
        extracted(body(block("본문", listOf(), 0)))
        val materials = materials()
        var opened = 0
        val of = Excerpts(store.db) { blob, large ->
            opened++
            materials.open(blob, large)
        }

        assertEquals(Excerpt.Shown("본문", cut = false), excerpt(head, of))
        assertEquals(Excerpt.Shown("본문", cut = false), of.kept(head))
        assertEquals(Excerpt.Shown("본문", cut = false), excerpt(head, of))
        assertEquals(1, opened)

        extracted(body(block("고친 본문", listOf(), 0)), at = "2026-03-03T01:00:01.000Z", id = NEWER_ID)

        assertEquals(Excerpt.Shown("고친 본문", cut = false), excerpt(head, of))
        assertEquals(2, opened)
    }

    @Test
    fun `a copy gone before it was read is fetched again once`() {
        extracted(body(block("본문", listOf(), 0)))
        val materials = materials()
        var opened = 0
        val of = Excerpts(store.db) { blob, large ->
            if (opened++ == 0) flowOf(Opened.Ready(File(folder.root, "gone"))) else materials.open(blob, large)
        }

        assertEquals(Excerpt.Shown("본문", cut = false), excerpt(head, of))
        assertEquals(2, opened)
    }

    @Test
    fun `a copy gone again after it was fetched again says it was cleared`() {
        extracted(body(block("본문", listOf(), 0)))
        var opened = 0
        val of = Excerpts(store.db) { _, _ ->
            opened++
            flowOf(Opened.Ready(File(folder.root, "gone")))
        }

        assertEquals(Excerpt.Unavailable(Reason.CLEARED), excerpt(head, of))
        assertEquals(2, opened)
    }

    @Test
    fun `a body the cap cuts between two characters shows the head`() {
        val filler = "a".repeat(600_000)
        extracted(
            body(
                block("머리 문단", listOf(), 0),
                block(filler, listOf("본문"), 0),
                block(filler, listOf("본문"), 1),
                block("인용한 문단", listOf("끝"), 0),
            ),
        )

        val excerpt = excerpt(Excerpts.Ask(SNAPSHOT, docPath(listOf("끝"), 0))) as Excerpt.Shown

        assertTrue(excerpt.text.startsWith("머리 문단\n"))
        assertTrue(excerpt.cut)
        assertTrue(excerpt.missed)
    }

    @Test
    fun `what a newer extraction replaced is not kept for its card`() {
        extracted(body(block("본문", listOf(), 0)))
        val of = excerpts()
        assertEquals(Excerpt.Shown("본문", cut = false), excerpt(head, of))

        extracted(body(block("고친 본문", listOf(), 0)), at = "2026-03-03T01:00:01.000Z", id = NEWER_ID)

        assertNull(of.kept(head))
    }

    @Test
    fun `an excerpt that did not come is asked again, and comes once the Hub answers`() {
        extracted(body(block("본문", listOf(), 0)))
        hub.once({ true }, FakeHub.cut)
        val of = excerpts()

        assertEquals(Excerpt.Unavailable(Reason.OFFLINE), excerpt(head, of))
        assertNull(of.kept(head))
        assertEquals(Excerpt.Shown("본문", cut = false), excerpt(head, of))
    }

    @Test
    fun `a web_snapshot's long head is its head, not a doc_path that missed`() {
        val long = "가나다라마바사아자차".repeat(Excerpts.CHARS)
        extracted(body(block(long, listOf(), 0)))

        assertEquals(Excerpt.Shown(long.take(Excerpts.CHARS), cut = true, missed = false), excerpt(head))
    }

    private fun docPath(headings: List<String>, index: Long) = Locator.DocPath(1, SNAPSHOT, headings, index)

    private companion object {
        val URL = "https://hub.example.invalid/".toHttpUrl()
        val PAGE = "<html><body><h1>2026 장학금 공지</h1><p>신청은 3월 16일까지입니다.</p></body></html>".toByteArray()
        val SNAPSHOT = FakeHub.digestOf(PAGE)
        const val OTHER = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
        const val CAPTURE = "0f8fad5b-d9cb-469f-a165-70867728950e"
        const val SNAPSHOT_ID = "7c9e6679-7425-40de-944b-e07fc1f90ae7"
        const val EXTRACTION_ID = "8d9f7780-8536-41ef-855c-f18ad2fa1bf8"
        const val OLDER_ID = "1e2f3a4b-5c6d-4e7f-8a9b-0c1d2e3f4a5b"
        const val NEWER_ID = "2f3a4b5c-6d7e-4f8a-9b0c-1d2e3f4a5b6c"

        fun artifact(id: String, type: String, subject: String, content: String, at: String, fetched: Boolean = false): String {
            val fetch = if (fetched) ""","fetched":{"final_url":"https://example.invalid/notice","media_type":"text/html"}""" else ""
            return """{"artifact_type":"$type","content_blob":"$content","created_at":"$at","id":"$id","input_hashes":[],""" +
                """"job_key":"$type:$id","pipeline_version":"1","subject_ref":"$subject"$fetch}"""
        }

        var blocks = 0

        /** A block as the html extractor writes one: its keys in canonical order, a doc_path ref on the snapshot. */
        fun block(text: String, headings: List<String>, index: Long, type: String = "paragraph"): String {
            val path = headings.joinToString(",") { "\"$it\"" }
            val payload = if (type == "heading") ""","payload":{"level":1}""" else ""
            val id = "%064x".format(++blocks)
            return """{"block_type":"$type","id":"$id"$payload,"refs":[{"block_index":$index,"blob":"$SNAPSHOT",""" +
                """"heading_path":[$path],"kind":"doc_path","v":1}],"text":"$text"}"""
        }

        fun body(vararg blocks: String): ByteArray =
            """{"blob":"$SNAPSHOT","blocks":[${blocks.joinToString(",")}],"extractor":{"id":"html","params":{},"version":"1"},"v":1}"""
                .toByteArray()
    }
}
