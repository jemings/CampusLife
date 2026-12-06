package campuslife.android.sync

import campuslife.android.data.BlobFiles
import campuslife.android.data.HubCopies
import campuslife.android.data.SyncStoreTest.MovingClock
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MaterialFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clock = MovingClock(Instant.parse("2026-03-02T01:00:00.000Z"))
    private val hub = FakeHub()
    private val slides = "슬라이드 4주차: 트리와 순회".repeat(40).toByteArray()
    private val sha = FakeHub.digestOf(slides)
    private lateinit var originals: BlobFiles
    private lateinit var copiesDir: File
    private var room = Long.MAX_VALUE
    private var paired = true

    @Before
    fun open() {
        originals = BlobFiles(folder.newFolder("blobs"))
        copiesDir = File(folder.root, "hub-copies")
        hub.stored[sha] = slides
    }

    private fun copies(mostBytes: Long = HubCopies.MOST_BYTES) = HubCopies(copiesDir, clock, mostBytes) { room }

    private fun materials(copies: HubCopies = copies()) = MaterialFiles(originals, copies, {
        if (paired) HubClient(URL, FakeHub.HUB_ID, FakeHub.TOKEN, OkHttpClient.Builder().addInterceptor(hub).build()) else null
    })

    private fun MaterialFiles.opened(sha256: String = sha): List<Opened> = runBlocking { open(sha256).toList() }

    private fun downloads(sha256: String = sha) = hub.asked("GET", "/v1/blobs/$sha256")

    private fun part(sha256: String = sha) = File(copiesDir, "$sha256.part")

    private fun copy(sha256: String = sha) = File(copiesDir, sha256)

    @Test
    fun `a material not here comes whole from the Hub and opens as the copy whose bytes hash to its sha256`() {
        val opened = materials().opened()

        val ready = opened.last() as Opened.Ready
        assertEquals(copy(), ready.file)
        assertArrayEquals(slides, ready.file.readBytes())
        assertNull(downloads().single().headers["Range"])
        assertNull(downloads().single().headers["If-None-Match"])
        assertFalse(part().exists())
        val progress = opened.filterIsInstance<Opened.Progress>()
        assertTrue(progress.all { it.of == slides.size.toLong() && it.bytes in 0..slides.size.toLong() })
        assertEquals(progress, progress.sortedBy { it.bytes })
    }

    @Test
    fun `a copy fetched before opens without asking the Hub again`() {
        materials().opened()

        val again = materials().opened()

        assertEquals(listOf(Opened.Ready(copy())), again)
        assertEquals(1, downloads().size)
    }

    @Test
    fun `the original kept here opens first, and the Hub is not asked`() {
        originals.put(listOf { slides.inputStream() }) {}

        val opened = materials().opened()

        assertEquals(listOf(Opened.Ready(originals.file(sha))), opened)
        assertTrue(hub.requests.isEmpty())
        assertFalse(copiesDir.exists() && copiesDir.list().orEmpty().isNotEmpty())
    }

    @Test
    fun `a download cut on the way leaves its part, and the next open takes only the rest`() {
        val half = slides.size / 2
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            hub.blobBytes(request, 200, ByteArray(0), null).newBuilder()
                .body(CutAfter(slides.copyOf(half)).buffer().asResponseBody(OCTETS, slides.size.toLong()))
                .build()
        }

        assertEquals(Opened.Unavailable(Reason.OFFLINE), materials().opened().last())
        assertEquals(half.toLong(), part().length())

        val ready = materials().opened().last() as Opened.Ready
        assertArrayEquals(slides, ready.file.readBytes())
        assertEquals("bytes=$half-", downloads().last().headers["Range"])
        assertFalse(part().exists())
    }

    @Test
    fun `a part that does not start the Blob is dropped once the whole fails its hash, and the Blob comes again from the start`() {
        copiesDir.mkdirs()
        part().writeBytes("다른 파일의 앞부분".toByteArray())

        val ready = materials().opened().last() as Opened.Ready

        assertArrayEquals(slides, ready.file.readBytes())
        assertEquals(listOf("bytes=${"다른 파일의 앞부분".toByteArray().size}-", null), downloads().map { it.headers["Range"] })
        assertFalse(part().exists())
    }

    @Test
    fun `a 206 that starts anywhere but the end of the part is dropped, and the Blob comes again from the start`() {
        copiesDir.mkdirs()
        part().writeBytes(slides.copyOf(10))
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            hub.blobBytes(request, 206, slides.copyOfRange(4, slides.size), "bytes 4-${slides.size - 1}/${slides.size}")
        }

        val ready = materials().opened().last() as Opened.Ready

        assertArrayEquals(slides, ready.file.readBytes())
        assertEquals(listOf("bytes=10-", null), downloads().map { it.headers["Range"] })
    }

    @Test
    fun `a whole part the process died before naming is checked and opens when the Hub says nothing is left to send`() {
        copiesDir.mkdirs()
        part().writeBytes(slides)

        val opened = materials().opened()

        assertEquals(Opened.Ready(copy()), opened.last())
        assertEquals(listOf("bytes=${slides.size}-"), downloads().map { it.headers["Range"] })
    }

    @Test
    fun `bytes that never hash to the sha256 are damaged, fetched twice from the start and not kept`() {
        hub.stored[sha] = "변조된 바이트".toByteArray()

        val opened = materials().opened()

        assertEquals(Opened.Unavailable(Reason.DAMAGED), opened.last())
        assertEquals(listOf(null, null), downloads().map { it.headers["Range"] })
        assertFalse(part().exists())
        assertFalse(copy().exists())
    }

    @Test
    fun `a Blob the Hub does not hold is not on the Hub`() {
        hub.stored.remove(sha)

        assertEquals(Opened.Unavailable(Reason.NOT_ON_HUB), materials().opened().last())
    }

    @Test
    fun `a refused token is left to the reissue the sync already has`() {
        hub.refuseToken = "unauthorized"

        assertEquals(Opened.Unavailable(Reason.UNAUTHORIZED), materials().opened().last())
        assertEquals(listOf("GET /v1/blobs/$sha"), hub.requests.map { "${it.method} ${it.path}" })
    }

    @Test
    fun `too little room for the rest of the Blob is damaged before a byte is written`() {
        room = slides.size - 1L

        assertEquals(Opened.Unavailable(Reason.DAMAGED), materials().opened().last())
        assertFalse(part().exists())
        assertFalse(copy().exists())
    }

    @Test
    fun `no connection is offline, and an answer from another Hub is another Hub`() {
        hub.once({ true }, FakeHub.cut)
        assertEquals(Opened.Unavailable(Reason.OFFLINE), materials().opened().last())

        hub.once({ true }) { request -> hub.response(request, 200, "", hub = OTHER_HUB_ID) }
        assertEquals(Opened.Unavailable(Reason.OTHER_HUB), materials().opened().last())
    }

    @Test
    fun `without a pairing there is no Hub to fetch from`() {
        paired = false

        assertEquals(listOf(Opened.Unavailable(Reason.NOT_PAIRED)), materials().opened())
    }

    @Test
    fun `past the most bytes, the copies opened longest ago go and the one opening stays`() {
        val (a, b, c) = listOf("가".repeat(4), "나".repeat(4), "다".repeat(4)).map { it.toByteArray() }
        for (bytes in listOf(a, b, c)) hub.stored[FakeHub.digestOf(bytes)] = bytes
        val materials = materials(copies(mostBytes = (a.size + b.size).toLong()))

        for (bytes in listOf(a, b, a, c)) {
            materials.opened(FakeHub.digestOf(bytes))
            clock.now = clock.now.plus(Duration.ofMinutes(1))
        }

        assertTrue(copy(FakeHub.digestOf(a)).exists())
        assertFalse(copy(FakeHub.digestOf(b)).exists())
        assertTrue(copy(FakeHub.digestOf(c)).exists())
    }

    @Test
    fun `a copy larger than the most bytes still opens, alone`() {
        val materials = materials(copies(mostBytes = 1))

        assertEquals(Opened.Ready(copy()), materials.opened().last())
        assertTrue(copy().exists())
    }

    @Test
    fun `clearing drops every copy and part`() {
        val copies = copies()
        materials(copies).opened()
        part("22".repeat(32)).writeBytes(ByteArray(3))

        copies.clear()

        assertTrue(copiesDir.list().orEmpty().isEmpty())
    }

    /** A body that gives [bytes] and then loses the connection, as a phone leaving coverage mid-download. */
    private class CutAfter(bytes: ByteArray) : Source {
        private val left = Buffer().write(bytes)

        override fun read(sink: Buffer, byteCount: Long): Long =
            if (left.size == 0L) throw IOException("connection cut") else left.read(sink, minOf(byteCount, left.size))

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
    }

    private companion object {
        val URL = "https://hub.example.invalid/".toHttpUrl()
        val OCTETS = "application/octet-stream".toMediaType()
        const val OTHER_HUB_ID = "9f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
    }
}
