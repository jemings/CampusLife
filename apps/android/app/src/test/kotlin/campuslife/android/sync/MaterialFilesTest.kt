package campuslife.android.sync

import campuslife.android.data.BlobFiles
import campuslife.android.data.HubCopies
import campuslife.android.data.SyncStoreTest.MovingClock
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Overlay
import campuslife.android.sync.MaterialFiles.Reason
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import org.junit.Assert.assertThrows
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

    private fun client(of: FakeHub = hub) = HubClient(URL, of.hubId, FakeHub.TOKEN, OkHttpClient.Builder().addInterceptor(of).build())

    private fun materials(copies: HubCopies = copies()) = MaterialFiles(originals, copies, { if (paired) client() else null }, metered = { false })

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
    fun `too little room for the rest of the Blob is no room, before a byte is written`() {
        room = slides.size - 1L

        assertEquals(Opened.Unavailable(Reason.NO_ROOM), materials().opened().last())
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

    @Test
    fun `a copy here opens while another Blob is still on its way`() = runBlocking {
        val other = "다른 강의 자료".repeat(4000).toByteArray()
        val otherSha = FakeHub.digestOf(other)
        hub.stored[otherSha] = other
        val materials = materials()
        materials.opened()
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$otherSha" }) { request -> held(request, other, gate) }
        val slow = async(Dispatchers.IO) { materials.open(otherSha).toList() }
        try {
            withTimeout(10_000) { while (downloads(otherSha).isEmpty()) delay(10) }
            assertEquals(Opened.Ready(copy()), withTimeout(2_000) { materials.open(sha).toList().last() })
        } finally {
            gate.countDown()
            slow.await()
        }
    }

    @Test
    fun `a Blob comes from the Hub while another is still on its way`() = runBlocking {
        val other = "다른 강의 자료".repeat(4000).toByteArray()
        val otherSha = FakeHub.digestOf(other)
        hub.stored[otherSha] = other
        val materials = materials()
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$otherSha" }) { request -> held(request, other, gate) }
        val slow = async(Dispatchers.IO) { materials.open(otherSha).toList() }
        try {
            withTimeout(10_000) { while (downloads(otherSha).isEmpty()) delay(10) }
            assertEquals(Opened.Ready(copy()), withTimeout(2_000) { materials.open(sha).toList().last() })
        } finally {
            gate.countDown()
            slow.await()
        }
    }

    @Test
    fun `two opens of one Blob fetch it once`() = runBlocking {
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> held(request, slides, gate) }
        val materials = materials()
        try {
            val first = async(Dispatchers.IO) { materials.open(sha).toList().last() }
            withTimeout(10_000) { while (downloads().isEmpty()) delay(10) }
            val second = async(Dispatchers.IO) { materials.open(sha).toList().last() }
            delay(200)
            gate.countDown()

            assertEquals(Opened.Ready(copy()), first.await())
            assertEquals(Opened.Ready(copy()), second.await())
            assertEquals(1, downloads().size)
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun `a sha256 that is not 64 lowercase hex names no file and asks no Hub`() {
        File(folder.root, "secret").writeBytes(byteArrayOf(1, 2, 3))

        for (name in listOf("../secret", sha.uppercase(), sha + "0", "")) {
            assertEquals(listOf(Opened.Unavailable(Reason.DAMAGED)), materials().opened(name))
        }
        assertTrue(hub.requests.isEmpty())
    }

    @Test
    fun `a name that is not a sha256 is a programming error to the copies and the Hub client`() {
        val copies = copies()
        for (name in listOf("../secret", sha.uppercase(), sha + "0", "")) {
            assertThrows(IllegalArgumentException::class.java) { copies.copy(name) }
            assertThrows(IllegalArgumentException::class.java) { copies.fetching(name) {} }
            assertThrows(IllegalArgumentException::class.java) { client().blob(name, 0) {} }
        }
        assertTrue(hub.requests.isEmpty())
    }

    @Test
    fun `a 200 to a Range request is the whole Blob over the part, kept from one download`() {
        copiesDir.mkdirs()
        part().writeBytes(slides.copyOf(10))
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> hub.blobBytes(request, 200, slides, null) }

        val ready = materials().opened().last() as Opened.Ready

        assertArrayEquals(slides, ready.file.readBytes())
        assertEquals(listOf("bytes=10-"), downloads().map { it.headers["Range"] })
    }

    @Test
    fun `a Hub that fails, or answers what this build cannot read, is offline`() {
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> hub.refusal(request, 503, "internal_error") }
        assertEquals(Opened.Unavailable(Reason.OFFLINE), materials().opened().last())

        copiesDir.mkdirs()
        part().writeBytes(slides.copyOf(10))
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            hub.blobBytes(request, 206, slides.copyOfRange(10, slides.size), null)
        }
        assertEquals(Opened.Unavailable(Reason.OFFLINE), materials().opened().last())
        assertEquals(10L, part().length())
    }

    @Test
    fun `a part that cannot be written is damaged after one download`() {
        copiesDir.mkdirs()
        copiesDir.setWritable(false)
        try {
            assertEquals(Opened.Unavailable(Reason.DAMAGED), materials().opened().last())
            assertEquals(1, downloads().size)
        } finally {
            copiesDir.setWritable(true)
        }
    }

    @Test
    fun `a whole part that cannot be named as the copy is damaged`() {
        File(copy(), "in the way").apply { parentFile!!.mkdirs() }.writeBytes(byteArrayOf(1))

        assertEquals(Opened.Unavailable(Reason.DAMAGED), materials().opened().last())
        assertEquals(1, downloads().size)
    }

    @Test
    fun `a collector that stops waiting stops the fetch, and the part keeps what came`() = runBlocking {
        val half = slides.size / 2
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            hub.blobBytes(request, 200, ByteArray(0), null).newBuilder()
                .body(HeldAfter(slides, half, gate).buffer().asResponseBody(OCTETS, slides.size.toLong()))
                .build()
        }
        val materials = materials()
        val collecting = launch(Dispatchers.IO) { materials.open(sha).collect {} }
        try {
            withTimeout(10_000) { while (part().length() < half) delay(10) }
            collecting.cancel()
        } finally {
            gate.countDown()
        }
        collecting.join()

        assertFalse(copy().exists())
        assertTrue(part().length() in half.toLong() until slides.size.toLong())
        assertEquals(1, downloads().size)
    }

    @Test
    fun `clearing while a Blob comes ends the fetch and leaves no copy`() {
        val copies = copies()
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> halfway(request) { copies.clear() } }

        assertEquals(Opened.Unavailable(Reason.CLEARED), materials(copies).opened().last())
        assertFalse(copy().exists())
        assertFalse(part().exists())
        assertEquals(1, downloads().size)
    }

    @Test
    fun `an open the copies were cleared under starts over once, from the pairing, the original and the copy`() {
        val copies = copies()
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            halfway(request) {
                copies.clear()
                paired = false
            }
        }
        assertEquals(Opened.Unavailable(Reason.NOT_PAIRED), materials(copies).opened().last())

        paired = true
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            halfway(request) {
                copies.clear()
                originals.put(listOf { slides.inputStream() }) {}
            }
        }
        assertEquals(Opened.Ready(originals.file(sha)), materials(copies).opened().last())
        assertEquals(2, downloads().size)
    }

    @Test
    fun `moving to another Hub while a Blob comes asks the old Hub nothing more`() {
        val copies = copies()
        val next = FakeHub(hubId = OTHER_HUB_ID)
        var current = hub
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            halfway(request) {
                copies.clear()
                current = next
            }
        }

        val opened = runBlocking { MaterialFiles(originals, copies, { client(current) }, metered = { false }).open(sha).toList() }

        assertEquals(Opened.Unavailable(Reason.CLEARED), opened.last())
        assertFalse(copy().exists())
        assertEquals(1, downloads().size)
        assertTrue(next.requests.isEmpty())
    }

    @Test
    fun `a copy's bytes reach the disk before its name does, and its name before it opens`() {
        val events = mutableListOf<String>()
        val copies = object : HubCopies(copiesDir, clock, HubCopies.MOST_BYTES, { room }) {
            override fun force(file: File) {
                events += "bytes of ${file.name}, the copy named: ${copy().exists()}"
                super.force(file)
            }

            override fun forceDirectory() {
                events += "names, the copy named: ${copy().exists()}"
                super.forceDirectory()
            }
        }

        assertEquals(Opened.Ready(copy()), materials(copies).opened().last())
        assertEquals(listOf("bytes of $sha.part, the copy named: false", "names, the copy named: true"), events)
    }

    @Test
    fun `a fetch leaves the margin free on the volume`() {
        room = HubCopies.ROOM_MARGIN + slides.size - 1
        assertEquals(Opened.Unavailable(Reason.NO_ROOM), materials().opened().last())
        assertFalse(part().exists())

        room = HubCopies.ROOM_MARGIN + slides.size
        assertEquals(Opened.Ready(copy()), materials().opened().last())
    }

    @Test
    fun `without room, the copies opened longest ago go first, and the fetch goes on once there is`() {
        val (older, newer) = listOf("오래된 자료".repeat(10), "최근 자료".repeat(10)).map { it.toByteArray() }
        for (bytes in listOf(older, newer)) hub.stored[FakeHub.digestOf(bytes)] = bytes
        var capacity = Long.MAX_VALUE
        val materials = materials(HubCopies(copiesDir, clock) { capacity - used() })
        for (bytes in listOf(older, newer)) {
            materials.opened(FakeHub.digestOf(bytes))
            clock.now = clock.now.plus(Duration.ofMinutes(1))
        }

        capacity = used() + HubCopies.ROOM_MARGIN + slides.size - 1

        assertEquals(Opened.Ready(copy()), materials.opened().last())
        assertFalse(copy(FakeHub.digestOf(older)).exists())
        assertTrue(copy(FakeHub.digestOf(newer)).exists())
    }

    @Test
    fun `when dropping every other copy would still leave too little room, none is dropped`() {
        val older = "오래된 자료".repeat(10).toByteArray()
        hub.stored[FakeHub.digestOf(older)] = older
        var capacity = Long.MAX_VALUE
        val materials = materials(HubCopies(copiesDir, clock) { capacity - used() })
        materials.opened(FakeHub.digestOf(older))

        capacity = HubCopies.ROOM_MARGIN + slides.size - 1

        assertEquals(Opened.Unavailable(Reason.NO_ROOM), materials.opened().last())
        assertTrue(copy(FakeHub.digestOf(older)).exists())
    }

    @Test
    fun `a part no open is writing counts toward the most bytes and goes first`() {
        copiesDir.mkdirs()
        val left = part("22".repeat(32)).apply { writeBytes(ByteArray(slides.size)) }

        assertEquals(Opened.Ready(copy()), materials(copies(mostBytes = slides.size.toLong())).opened().last())
        assertFalse(left.exists())
    }

    @Test
    fun `trimming past the most bytes leaves the part another open is writing`() = runBlocking {
        val other = "다른 강의 자료".repeat(4000).toByteArray()
        val otherSha = FakeHub.digestOf(other)
        hub.stored[otherSha] = other
        val materials = materials(copies(mostBytes = slides.size.toLong()))
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$otherSha" }) { request ->
            hub.blobBytes(request, 200, ByteArray(0), null).newBuilder()
                .body(HeldAfter(other, other.size / 2, gate).buffer().asResponseBody(OCTETS, other.size.toLong()))
                .build()
        }
        val slow = async(Dispatchers.IO) { materials.open(otherSha).toList().last() }
        try {
            withTimeout(10_000) { while (part(otherSha).length() < other.size / 2) delay(10) }
            assertEquals(Opened.Ready(copy()), withTimeout(2_000) { materials.open(sha).toList().last() })
        } finally {
            gate.countDown()
        }
        assertEquals(Opened.Ready(copy(otherSha)), slow.await())
    }

    @Test
    fun `clearing while the request for the rest is on its way fetches nothing more and leaves no copy`() {
        val copies = copies()
        copiesDir.mkdirs()
        part().writeBytes(slides.copyOf(10))
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            copies.clear()
            hub.blobBytes(request, 206, slides.copyOfRange(10, slides.size), "bytes 10-${slides.size - 1}/${slides.size}")
        }

        assertEquals(Opened.Unavailable(Reason.CLEARED), materials(copies).opened().last())
        assertFalse(copy().exists())
        assertEquals(1, downloads().size)
    }

    @Test
    fun `moving to another Hub while the request is on its way asks the old Hub nothing more`() {
        val copies = copies()
        copiesDir.mkdirs()
        part().writeBytes(slides.copyOf(10))
        val next = FakeHub(hubId = OTHER_HUB_ID)
        var current = hub
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            copies.clear()
            current = next
            hub.blobBytes(request, 206, slides.copyOfRange(10, slides.size), "bytes 10-${slides.size - 1}/${slides.size}")
        }

        val opened = runBlocking { MaterialFiles(originals, copies, { client(current) }, metered = { false }).open(sha).toList() }

        assertEquals(Opened.Unavailable(Reason.CLEARED), opened.last())
        assertEquals(1, downloads().size)
        assertTrue(next.requests.isEmpty())
    }

    @Test
    fun `clearing while the request is on its way leaves no copy`() {
        val copies = copies()
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            copies.clear()
            hub.blobBytes(request, 200, slides, null)
        }

        assertEquals(Opened.Unavailable(Reason.CLEARED), materials(copies).opened().last())
        assertFalse(copy().exists())
    }

    @Test
    fun `two fetches at once still leave the margin free`() = runBlocking {
        val other = "다른 강의 자료".repeat(4000).toByteArray()
        val otherSha = FakeHub.digestOf(other)
        hub.stored[otherSha] = other
        val capacity = HubCopies.ROOM_MARGIN + other.size + slides.size - 1
        val materials = materials(HubCopies(copiesDir, clock) { capacity - used() })
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$otherSha" }) { request -> held(request, other, gate) }
        val slow = async(Dispatchers.IO) { materials.open(otherSha).toList().last() }
        try {
            withTimeout(10_000) { while (!part(otherSha).exists()) delay(10) }
            withTimeout(2_000) { materials.open(sha).toList().last() }
        } finally {
            gate.countDown()
        }
        slow.await()

        assertTrue(capacity - used() >= HubCopies.ROOM_MARGIN)
    }

    @Test
    fun `a copy here opens while another Blob's copy is being synced`() = runBlocking {
        val other = "다른 강의 자료".repeat(4000).toByteArray()
        val otherSha = FakeHub.digestOf(other)
        hub.stored[otherSha] = other
        val syncing = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val copies = object : HubCopies(copiesDir, clock, HubCopies.MOST_BYTES, { room }) {
            override fun force(file: File) {
                if (file.name == "$otherSha.part") {
                    syncing.countDown()
                    gate.await()
                }
                super.force(file)
            }
        }
        val materials = materials(copies)
        materials.opened()
        val slow = async(Dispatchers.IO) { materials.open(otherSha).toList() }
        try {
            assertTrue(syncing.await(10, TimeUnit.SECONDS))
            val opening = async(Dispatchers.IO) { materials.open(sha).toList().last() }
            val opened = withTimeoutOrNull(2_000) { opening.await() }
            gate.countDown()
            opening.await()

            assertEquals(Opened.Ready(copy()), opened)
        } finally {
            gate.countDown()
            slow.await()
        }
    }

    @Test
    fun `a Blob's lock goes once no open holds or waits for it`() = runBlocking {
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> held(request, slides, gate) }
        val materials = materials()
        val first = async(Dispatchers.IO) { materials.open(sha).toList().last() }
        try {
            withTimeout(10_000) { while (downloads().isEmpty()) delay(10) }
            assertEquals(1, materials.locksHeld())
        } finally {
            gate.countDown()
        }
        first.await()
        val other = "다른 강의 자료".toByteArray().also { hub.stored[FakeHub.digestOf(it)] = it }
        materials.opened(FakeHub.digestOf(other))

        assertEquals(0, materials.locksHeld())
    }

    @Test
    fun `a fetch a clear took stops, and holds no room for the rest of its Blob`() = runBlocking {
        val other = "다른 강의 자료".repeat(4000).toByteArray()
        val otherSha = FakeHub.digestOf(other)
        hub.stored[otherSha] = other
        var capacity = Long.MAX_VALUE
        val copies = HubCopies(copiesDir, clock) { capacity - used() }
        val materials = materials(copies)
        val gate = CountDownLatch(1)
        val body = HeldAfter(other, other.size / 2, gate)
        hub.once({ it.path == "/v1/blobs/$otherSha" }) { request ->
            hub.blobBytes(request, 200, ByteArray(0), null).newBuilder()
                .body(body.buffer().asResponseBody(OCTETS, other.size.toLong()))
                .build()
        }
        val slow = async(Dispatchers.IO) { materials.open(otherSha).toList() }
        try {
            withTimeout(10_000) { while (part(otherSha).length() < other.size / 2) delay(10) }
            copies.clear()
            capacity = HubCopies.ROOM_MARGIN + slides.size.toLong()

            assertEquals(Opened.Ready(copy()), withTimeout(2_000) { materials.open(sha).toList().last() })
        } finally {
            gate.countDown()
        }
        assertEquals(Opened.Unavailable(Reason.CLEARED), slow.await().last())
        assertTrue(body.given < other.size)
    }

    @Test
    fun `a prune that drops the part while the request for the rest is on its way fetches nothing more`() {
        val copies = copies()
        copiesDir.mkdirs()
        part().writeBytes(slides.copyOf(10))
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            copies.prune { emptySet() }
            hub.blobBytes(request, 206, slides.copyOfRange(10, slides.size), "bytes 10-${slides.size - 1}/${slides.size}")
        }

        assertEquals(Opened.Unavailable(Reason.CLEARED), materials(copies).opened().last())
        assertFalse(copy().exists())
        assertFalse(part().exists())
        assertEquals(1, downloads().size)
    }

    @Test
    fun `a prune that drops another Blob's part leaves a fetch of a named Blob alone`() {
        val copies = copies()
        copiesDir.mkdirs()
        val left = part("22".repeat(32)).apply { writeBytes(ByteArray(3)) }
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            copies.prune { setOf(sha) }
            hub.blobBytes(request, 200, slides, null)
        }

        assertEquals(Opened.Ready(copy()), materials(copies).opened().last())
        assertFalse(left.exists())
    }

    @Test
    fun `without room, a part no open is writing goes with the copies, the one written longest ago first`() {
        val newer = "최근 자료".repeat(10).toByteArray()
        hub.stored[FakeHub.digestOf(newer)] = newer
        var capacity = Long.MAX_VALUE
        val materials = materials(HubCopies(copiesDir, clock) { capacity - used() })
        copiesDir.mkdirs()
        val left = part("22".repeat(32)).apply { writeBytes(ByteArray(slides.size)); setLastModified(clock.millis()) }
        clock.now = clock.now.plus(Duration.ofMinutes(1))
        materials.opened(FakeHub.digestOf(newer))
        clock.now = clock.now.plus(Duration.ofMinutes(1))

        capacity = used() + HubCopies.ROOM_MARGIN + slides.size - 1

        assertEquals(Opened.Ready(copy()), materials.opened().last())
        assertFalse(left.exists())
        assertTrue(copy(FakeHub.digestOf(newer)).exists())
    }

    @Test
    fun `without room, the part another open is writing stays and that open still ends with its copy`() = runBlocking {
        val other = "다른 강의 자료".repeat(4000).toByteArray()
        val otherSha = FakeHub.digestOf(other)
        hub.stored[otherSha] = other
        val capacity = HubCopies.ROOM_MARGIN + other.size + slides.size - 1L
        val materials = materials(HubCopies(copiesDir, clock) { capacity - used() })
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$otherSha" }) { request ->
            hub.blobBytes(request, 200, ByteArray(0), null).newBuilder()
                .body(HeldAfter(other, other.size / 2, gate).buffer().asResponseBody(OCTETS, other.size.toLong()))
                .build()
        }
        val slow = async(Dispatchers.IO) { materials.open(otherSha).toList().last() }
        try {
            withTimeout(10_000) { while (part(otherSha).length() < other.size / 2) delay(10) }
            assertEquals(Opened.Unavailable(Reason.NO_ROOM), withTimeout(2_000) { materials.open(sha).toList().last() })
        } finally {
            gate.countDown()
        }
        assertEquals(Opened.Ready(copy(otherSha)), slow.await())
    }

    @Test
    fun `a Blob's lock stays while an open waits for it, so a third open waits as well`() = runBlocking {
        val refused = CountDownLatch(1)
        val gate = CountDownLatch(1)
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> refused.await(); hub.refusal(request, 503, "internal_error") }
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> held(request, slides, gate) }
        val materials = materials()
        try {
            val first = async(Dispatchers.IO) { materials.open(sha).toList().last() }
            withTimeout(10_000) { while (downloads().isEmpty()) delay(10) }
            val second = async(Dispatchers.IO) { materials.open(sha).toList().last() }
            delay(200)
            refused.countDown()
            withTimeout(10_000) { while (downloads().size < 2) delay(10) }
            val third = async(Dispatchers.IO) { materials.open(sha).toList().last() }
            delay(200)
            gate.countDown()

            assertEquals(Opened.Unavailable(Reason.OFFLINE), first.await())
            assertEquals(Opened.Ready(copy()), second.await())
            assertEquals(Opened.Ready(copy()), third.await())
            assertEquals(2, downloads().size)
        } finally {
            refused.countDown()
            gate.countDown()
        }
    }

    @Test
    fun `a volume that fills before the copy is synced is no room`() {
        val copies = object : HubCopies(copiesDir, clock, HubCopies.MOST_BYTES, { room }) {
            override fun force(file: File) {
                room = 0
                throw IOException("fsync failed: ENOSPC (No space left on device)")
            }
        }

        assertEquals(Opened.Unavailable(Reason.NO_ROOM), materials(copies).opened().last())
    }

    private fun metered(largeBytes: Long, metered: Boolean = true) =
        MaterialFiles(originals, copies(), { client() }, metered = { metered }, largeBytes = largeBytes)

    @Test
    fun `a Blob past the large size on a metered network asks first, and nothing is written`() {
        val opened = metered(largeBytes = slides.size - 1L).opened()

        assertEquals(Opened.Large(slides.size.toLong()), opened.last())
        assertFalse(part().exists())
        assertFalse(copy().exists())
    }

    @Test
    fun `the user's yes fetches a large Blob on a metered network`() {
        val opened = runBlocking { metered(largeBytes = slides.size - 1L).open(sha, large = true).toList() }

        assertEquals(Opened.Ready(copy()), opened.last())
    }

    @Test
    fun `a large Blob on an unmetered network comes without asking`() {
        assertEquals(Opened.Ready(copy()), metered(largeBytes = slides.size - 1L, metered = false).opened().last())
    }

    @Test
    fun `only the bytes still to come count toward the large size`() {
        copiesDir.mkdirs()
        part().writeBytes(slides.copyOf(10))

        assertEquals(Opened.Ready(copy()), metered(largeBytes = slides.size - 10L).opened().last())
        assertEquals("bytes=10-", downloads().single().headers["Range"])
    }

    @Test
    fun `a Blob at the large size comes without asking`() {
        assertEquals(Opened.Ready(copy()), metered(largeBytes = slides.size.toLong()).opened().last())
    }

    @Test
    fun `clearing while the request of a large Blob is on its way over a metered network ends as cleared`() {
        val copies = copies()
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            copies.clear()
            hub.blobBytes(request, 200, slides, null)
        }
        val materials = MaterialFiles(originals, copies, { client() }, metered = { true }, largeBytes = slides.size - 1L)

        assertEquals(Opened.Unavailable(Reason.CLEARED), materials.opened().last())
    }

    private fun MaterialFiles.overlaid(ahead: Boolean, on: String = "33".repeat(32), sha256: String = sha): Overlay =
        runBlocking { overlay(sha256, on, if (ahead) clears() else null) }

    /** A copy of [bytes] bytes opened [minutes] after the test began. */
    private fun kept(sha256: String, minutes: Long, bytes: Long = 10): File {
        copiesDir.mkdirs()
        val copy = copy(sha256)
        RandomAccessFile(copy, "rw").use { it.setLength(bytes) }
        copy.setLastModified(clock.now.plus(Duration.ofMinutes(minutes)).toEpochMilli())
        return copy
    }

    @Test
    fun `an overlay fetched ahead takes no other copy's place, and comes while there is one`() {
        val other = kept("22".repeat(32), minutes = -60)

        assertEquals(Overlay.Unavailable(Reason.NO_ROOM), materials(copies(mostBytes = slides.size + 9L)).overlaid(ahead = true))
        assertTrue(other.exists())
        assertFalse(copy().exists() || part().exists())

        assertEquals(Overlay.Here(copy()), materials(copies(mostBytes = slides.size + 10L)).overlaid(ahead = true))
        assertTrue(other.exists())
    }

    @Test
    fun `an overlay fetched ahead drops no copy for room on the volume`() {
        val other = kept("22".repeat(32), minutes = -60)
        val capacity = used() + HubCopies.ROOM_MARGIN + slides.size - 1

        assertEquals(Overlay.Unavailable(Reason.NO_ROOM), materials(HubCopies(copiesDir, clock) { capacity - used() }).overlaid(ahead = true))

        assertTrue(other.exists())
    }

    @Test
    fun `an overlay fetched ahead whose place another material took on the way is not kept, and drops nothing`() {
        var other: File? = null
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> halfway(request) { other = kept("22".repeat(32), minutes = 0) } }

        assertEquals(Overlay.Unavailable(Reason.NO_ROOM), materials(copies(mostBytes = slides.size + 9L)).overlaid(ahead = true))

        assertTrue(other!!.exists())
        assertFalse(copy().exists() || part().exists())
    }

    @Test
    fun `the overlay of the page on screen takes another copy's place, and never that of the PDF it lies on`() {
        val pdf = "33".repeat(32)
        val (open, other) = kept(pdf, minutes = -60) to kept("22".repeat(32), minutes = -30)

        assertEquals(Overlay.Here(copy()), materials(copies(mostBytes = slides.size + 10L)).overlaid(ahead = false, on = pdf))

        assertTrue(open.exists())
        assertFalse(other.exists())
    }

    @Test
    fun `room on the volume for the overlay of the page on screen is not made with the PDF it lies on`() {
        val pdf = "33".repeat(32)
        val (open, other) = kept(pdf, minutes = -60) to kept("22".repeat(32), minutes = -30)
        val capacity = used() + HubCopies.ROOM_MARGIN + slides.size - 1

        assertEquals(Overlay.Here(copy()), materials(HubCopies(copiesDir, clock) { capacity - used() }).overlaid(ahead = false, on = pdf))

        assertTrue(open.exists())
        assertFalse(other.exists())
    }

    /** Opens a material of [bytes] bytes, the newest here, with [files]. */
    private fun openAnother(files: MaterialFiles, bytes: Int = 10) {
        val more = ByteArray(bytes) { 7 }
        hub.stored[FakeHub.digestOf(more)] = more
        assertTrue(files.opened(FakeHub.digestOf(more)).last() is Opened.Ready)
    }

    @Test
    fun `an overlay fetched ahead is the first to go, before all the user opened, looked for or not`() {
        val opened = kept("22".repeat(32), minutes = -60 * 24 * 365)
        val files = materials(copies(mostBytes = slides.size + 10L))
        assertEquals(Overlay.Here(copy()), files.overlaid(ahead = true))
        assertEquals(copy(), files.overlayHeld(sha))
        assertEquals(Overlay.Here(copy()), files.overlaid(ahead = true))

        openAnother(files)

        assertTrue(opened.exists())
        assertFalse(copy().exists())
    }

    @Test
    fun `an overlay fetched ahead whose page came on the screen goes as any other copy`() {
        val opened = kept("22".repeat(32), minutes = -60)
        val files = materials(copies(mostBytes = slides.size + 10L))
        files.overlaid(ahead = true)

        files.overlaySeen(sha)
        openAnother(files)

        assertFalse(opened.exists())
        assertTrue(copy().exists())
    }

    @Test
    fun `what came of an overlay fetched ahead and cut is the first to go`() {
        val opened = kept("22".repeat(32), minutes = -60 * 24 * 365)
        hub.once({ it.path == "/v1/blobs/$sha" }) { request ->
            hub.blobBytes(request, 200, ByteArray(0), null).newBuilder()
                .body(CutAfter(slides.copyOf(slides.size / 2)).buffer().asResponseBody(OCTETS, slides.size.toLong()))
                .build()
        }
        val files = materials(copies(mostBytes = slides.size + 10L))
        assertEquals(Overlay.Unavailable(Reason.OFFLINE), files.overlaid(ahead = true))
        assertTrue(part().exists())

        openAnother(files, bytes = slides.size)

        assertTrue(opened.exists())
        assertFalse(part().exists())
    }

    /** The pages are fetched ahead in the order they are read, so what came last is the furthest off. */
    @Test
    fun `of the overlays fetched ahead the one of the page read next is not the first to go`() {
        val next = ByteArray(slides.size) { 3 }
        val far = ByteArray(slides.size) { 4 }
        for (bytes in listOf(next, far)) hub.stored[FakeHub.digestOf(bytes)] = bytes
        val files = materials(copies(mostBytes = slides.size * 2 + 5L))
        files.overlaid(ahead = true, sha256 = FakeHub.digestOf(next))
        clock.now = clock.now.plus(Duration.ofMinutes(1))
        files.overlaid(ahead = true, sha256 = FakeHub.digestOf(far))

        openAnother(files)

        assertTrue(copy(FakeHub.digestOf(next)).exists())
        assertFalse(copy(FakeHub.digestOf(far)).exists())
    }

    @Test
    fun `an overlay of the page on screen that the user cleared as it came is cleared, not gone from the Hub`() {
        val copies = copies()
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> halfway(request) { copies.clear() } }

        assertEquals(Overlay.Unavailable(Reason.CLEARED), materials(copies).overlaid(ahead = false))
    }

    @Test
    fun `an overlay thought of before a clear is not fetched ahead after it`() {
        val files = materials()
        val since = files.clears()
        files.clear()

        assertEquals(Overlay.Unavailable(Reason.CLEARED), runBlocking { files.overlay(sha, "33".repeat(32), since) })

        assertTrue(hub.requests.isEmpty())
    }

    /** What the user cleared is told so; this is what the Hub no longer has. */
    @Test
    fun `an overlay pruned as it came is gone from the Hub, not cleared`() {
        val copies = copies()
        hub.once({ it.path == "/v1/blobs/$sha" }) { request -> halfway(request) { copies.prune { emptySet() } } }

        assertEquals(Overlay.Unavailable(Reason.NOT_ON_HUB), materials(copies).overlaid(ahead = false))
    }

    @Test
    fun `an overlay over the most this phone draws is not fetched`() {
        val most = ByteArray(MaterialFiles.MOST_OVERLAY_BYTES.toInt())
        val more = ByteArray(most.size + 1)
        val (mostSha, moreSha) = FakeHub.digestOf(most) to FakeHub.digestOf(more)
        hub.stored += mapOf(mostSha to most, moreSha to more)
        val materials = materials()

        assertEquals(Overlay.Here(copy(mostSha)), materials.overlaid(ahead = false, sha256 = mostSha))
        assertEquals(Overlay.TooMuch, materials.overlaid(ahead = false, sha256 = moreSha))
        assertFalse(copy(moreSha).exists() || part(moreSha).exists())
    }

    @Test
    fun `an overlay over the most this phone draws is not given though it is here`() {
        val more = kept(sha, minutes = 0, bytes = MaterialFiles.MOST_OVERLAY_BYTES + 1)

        assertEquals(Overlay.TooMuch, materials().overlaid(ahead = false))
        assertNull(materials().overlayHeld(sha))

        RandomAccessFile(more, "rw").use { it.setLength(MaterialFiles.MOST_OVERLAY_BYTES) }
        assertEquals(more, materials().overlayHeld(sha))
        assertTrue(hub.requests.isEmpty())
    }

    private fun used() = copiesDir.listFiles().orEmpty().sumOf { it.length() }

    private fun held(request: okhttp3.Request, bytes: ByteArray, gate: CountDownLatch) =
        hub.blobBytes(request, 200, ByteArray(0), null).newBuilder()
            .body(HeldAfter(bytes, 0, gate).buffer().asResponseBody(OCTETS, bytes.size.toLong()))
            .build()

    private fun halfway(request: okhttp3.Request, then: () -> Unit) =
        hub.blobBytes(request, 200, ByteArray(0), null).newBuilder()
            .body(Halfway(slides, then).buffer().asResponseBody(OCTETS, slides.size.toLong()))
            .build()

    /** A body that gives the first [free] bytes, then nothing until [gate] opens, then the rest a little at a time. */
    private class HeldAfter(bytes: ByteArray, private val free: Int, private val gate: CountDownLatch) : Source {
        private val left = Buffer().write(bytes)
        var given = 0L
            private set

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (left.size == 0L) return -1L
            val most = if (given < free) free - given else {
                gate.await()
                TRICKLE
            }
            return left.read(sink, minOf(byteCount, left.size, most)).also { given += it }
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
    }

    /** A body that gives half of [bytes], runs [then] as another part of the app would meanwhile, then the rest. */
    private class Halfway(private val bytes: ByteArray, private val then: () -> Unit) : Source {
        private val left = Buffer().write(bytes)
        private var ran = false

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (left.size == 0L) return -1L
            if (!ran && left.size <= bytes.size / 2) {
                then()
                ran = true
            }
            return left.read(sink, minOf(byteCount, left.size, (bytes.size / 2).toLong()))
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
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
        const val TRICKLE = 16L
    }
}
