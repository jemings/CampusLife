package campuslife.android.github

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What leaves the phone, and where to (D56). */
class GitHubHttpTest {
    private val opened = mutableListOf<FakeConnection>()
    private val answers = ArrayDeque<FakeConnection.() -> Unit>()
    private val http = PlatformHttp { url -> FakeConnection(url).also { opened += it; answers.removeFirst()(it) } }

    @Test
    fun `an address is made only for GitHub's sign-in, its API and the files it hands out, over TLS`() {
        for (good in listOf("https://github.com/login", "https://api.github.com/user?page=2")) assertEquals(good, GitHubUrl.of(good)?.text)
        for (bad in listOf(
            "http://api.github.com/user", "https://example.com/", "https://api.github.com.example.com/", "https://github.com@example.com/",
            "https://example.com@github.com/", "https://github.com:8443/", "https://uploads.github.com/", "https://gist.github.com/", "ftp://github.com/",
            "https://github.com\\@example.com/", "//github.com/", "github.com", "", "https://", "https://github.com/#part",
        )) assertNull(bad, GitHubUrl.of(bad))
        assertEquals(setOf("github.com", "api.github.com", "codeload.github.com"), GitHubUrl.HOSTS)
    }

    @Test
    fun `the user's token goes to the API and to no other host`() {
        answers += { says(200, "{}") }

        http.send(Ask("GET", GitHubUrl.api("/user"), "ghu_synthetic"))

        assertEquals("Bearer ghu_synthetic", opened.single().sent["Authorization"])
        for (other in listOf("https://github.com/login", "https://codeload.github.com/a/b/legacy.zip/c")) {
            assertThrows(other, IllegalArgumentException::class.java) { Ask("GET", GitHubUrl.of(other)!!, "ghu_synthetic") }
        }
    }

    @Test
    fun `a redirect to another host is refused and that host never asked`() {
        for (elsewhere in listOf("https://example.com/user", "http://api.github.com/user", "https://github.com/user", "//example.com/", "::")) {
            opened.clear()
            answers += { says(302, "", "Location" to elsewhere) }

            assertThrows(elsewhere, GitHubTrouble.Strange::class.java) { http.send(Ask("GET", GitHubUrl.api("/user"), "ghu_synthetic")) }

            assertEquals(listOf("https://api.github.com/user"), opened.map { it.url.toString() })
        }
        assertTrue(opened.none { it.instanceFollowRedirects })
    }

    @Test
    fun `only who asks for all files is sent on to where they are, without the token and as they come`() {
        val files = "https://codeload.github.com/a/b/legacy.zip/c?token=synthetic"
        fun isSentOn() {
            opened.clear()
            answers.clear()
            answers += { says(302, "", "Location" to files) }
            answers += { says(200, "the files") }
        }
        isSentOn()
        var taken = ""
        val answer = http.send(Ask("GET", GitHubUrl.api("/repos/a/b/zipball/c"), "ghu_synthetic", take = { taken = it.readBytes().decodeToString() }))
        assertEquals(Triple(200, "the files", 0), Triple(answer.status, taken, answer.body.size))
        assertEquals(listOf("api.github.com", "codeload.github.com"), opened.map { it.url.host })
        assertEquals("Bearer ghu_synthetic", opened.first().sent["Authorization"])
        assertEquals(setOf("User-Agent"), opened.last().sent.keys)

        isSentOn()
        assertThrows(GitHubTrouble.Strange::class.java) { http.send(Ask("GET", GitHubUrl.api("/repos/a/b/zipball/c"), "ghu_synthetic")) }
        assertEquals(1, opened.size)

        // Those files send nobody on, back to the API neither.
        for (next in listOf("https://api.github.com/user", "https://github.com/a/b", "https://example.com/")) {
            opened.clear()
            answers.clear()
            answers += { says(302, "", "Location" to files) }
            answers += { says(302, "", "Location" to next) }
            assertThrows(next, GitHubTrouble.Strange::class.java) { http.send(Ask("GET", GitHubUrl.api("/zip"), "ghu_synthetic", take = { error("nothing came") })) }
            assertEquals(2, opened.size)
        }
    }

    @Test
    fun `a refusal is not taken for the files, and what the taker throws is told as it is`() {
        answers += { says(404, "{}") }
        assertEquals(404, http.send(Ask("GET", GitHubUrl.api("/zip"), take = { error("nothing came") })).status)

        answers += { says(200, "files") }
        val full = IOException("no room")
        val thrown = assertThrows(NotTaken::class.java) { http.send(Ask("GET", GitHubUrl.api("/zip"), take = { throw NotTaken(full) })) }
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === full })

        answers += { says(200, "files") }
        assertThrows(GitHubTrouble.Offline::class.java) { http.send(Ask("GET", GitHubUrl.api("/zip"), take = { throw IOException("cut off") })) }
    }

    @Test
    fun `a redirect on the same host is followed, a few times`() {
        answers += { says(301, "", "Location" to "/repositories/7") }
        answers += { says(200, "there") }
        assertEquals("there", http.send(Ask("GET", GitHubUrl.api("/repos/a/b"), "ghu_synthetic")).body.decodeToString())
        assertEquals("https://api.github.com/repositories/7", opened.last().url.toString())

        opened.clear()
        repeat(20) { answers += { says(302, "", "Location" to "/again") } }
        assertThrows(GitHubTrouble.Strange::class.java) { http.send(Ask("GET", GitHubUrl.api("/again"))) }
        assertEquals(4, opened.size)
    }

    @Test
    fun `what changes something is never sent on by a redirect`() {
        answers += { says(307, "", "Location" to "/user/repos") }

        assertThrows(GitHubTrouble.Strange::class.java) { http.send(Ask("POST", GitHubUrl.api("/user/repos"), "ghu_synthetic", Payload("application/json", ByteArray(2)))) }

        assertEquals(1, opened.size)
    }

    @Test
    fun `a body goes with its length, so that the platform cannot send it twice`() {
        answers += { says(201, "{}") }

        http.send(Ask("POST", GitHubUrl.api("/user/repos"), "ghu_synthetic", Payload("application/json", "{\"a\":1}".encodeToByteArray())))

        assertEquals(7L, opened.single().length)
        assertEquals("{\"a\":1}", opened.single().taken.toString("UTF-8"))
    }

    @Test
    fun `a refusal is an answer, with what it says`() {
        answers += { says(422, "{\"message\":\"no\"}", "Retry-After" to "7") }

        val answer = http.send(Ask("GET", GitHubUrl.api("/user")))

        assertEquals(422, answer.status)
        assertEquals("7", answer.header("retry-after"))
        assertArrayEquals("{\"message\":\"no\"}".encodeToByteArray(), answer.body)
    }

    @Test
    fun `each way a connection fails is told apart, and brings no text of its own along`() {
        val failures = mapOf(
            UnknownHostException("ghu_secret") to GitHubTrouble.Offline::class.java,
            ConnectException("ghu_secret") to GitHubTrouble.Offline::class.java,
            IOException("ghu_secret") to GitHubTrouble.Offline::class.java,
            SocketTimeoutException("ghu_secret") to GitHubTrouble.Slow::class.java,
            SSLHandshakeException("ghu_secret") to GitHubTrouble.NotTrusted::class.java,
        )
        for ((failure, trouble) in failures) {
            answers += { fails = failure }
            val thrown = assertThrows(trouble) { http.send(Ask("GET", GitHubUrl.api("/user"))) }
            assertNull(thrown.cause)
            assertFalse(thrown.stackTraceToString().contains("ghu_secret"))
        }
    }

    /** The platform says the same of both by the same names; only where there was no connection yet is it sure that nothing was sent. */
    @Test
    fun `what was not sent for want of a connection is told apart, and nothing else is`() {
        val failures = mapOf(
            UnknownHostException("ghu_secret") to GitHubTrouble.Unreached::class.java,
            ConnectException("ghu_secret") to GitHubTrouble.Unreached::class.java,
            NoRouteToHostException("ghu_secret") to GitHubTrouble.Unreached::class.java,
            SocketTimeoutException("ghu_secret") to GitHubTrouble.Unreached::class.java,
            IOException("ghu_secret") to GitHubTrouble.Offline::class.java,
            SSLHandshakeException("ghu_secret") to GitHubTrouble.NotTrusted::class.java,
        )
        for ((failure, trouble) in failures) {
            answers += { unreached = failure }
            val thrown = assertThrows(trouble) { http.send(Ask("POST", GitHubUrl.api("/user/repos"), "ghu_synthetic", Payload("application/json", ByteArray(2)))) }
            assertEquals(trouble != GitHubTrouble.Unreached::class.java, thrown.mayBeDone)
            assertEquals(0, opened.last().taken.size())
            assertFalse(thrown.stackTraceToString().contains("ghu_secret"))
        }
        for (failure in failures.keys) {
            answers += { fails = failure }
            val thrown = assertThrows(GitHubTrouble::class.java) { http.send(Ask("POST", GitHubUrl.api("/user/repos"), "ghu_synthetic", Payload("application/json", ByteArray(2)))) }
            assertEquals(2, opened.last().taken.size())
            assertTrue("$failure after it was sent", thrown.mayBeDone)
            answers += { cut = failure }
            val halfway = assertThrows(GitHubTrouble::class.java) { http.send(Ask("POST", GitHubUrl.api("/user/repos"), "ghu_synthetic", Payload("application/json", ByteArray(2)))) }
            assertTrue("$failure while it was sent", halfway.mayBeDone)
        }
    }

    @Test
    fun `an answer that does not end is given up`() {
        answers += {
            says(200, "")
            stream = object : InputStream() {
                override fun read(): Int = 1

                override fun read(into: ByteArray, off: Int, len: Int): Int = len
            }
        }

        assertThrows(GitHubTrouble.Strange::class.java) { http.send(Ask("GET", GitHubUrl.api("/user"))) }
    }

    @Test
    fun `GitHub is told who asks, and is waited for only so long`() {
        answers += { says(200, "{}") }
        http.send(Ask("GET", GitHubUrl.api("/user")))

        assertNotNull(opened.single().sent["User-Agent"])
        assertEquals("application/vnd.github+json", opened.single().sent["Accept"])
        assertTrue(opened.single().connectTimeout in 1..60_000 && opened.single().readTimeout in 1..60_000)
    }

    /** A byte now and then keeps the platform's own time from ever being over. */
    @Test
    fun `a request as a whole has an end`() {
        val drips = object : InputStream() {
            var closed = false

            override fun read(): Int = if (closed) throw IOException("closed") else 1.also { Thread.sleep(20) }

            override fun read(into: ByteArray, off: Int, len: Int): Int = read().let { 1 }
        }
        answers += {
            says(200, "")
            stream = drips
            ends = { drips.closed = true }
        }
        val begun = System.nanoTime()

        assertThrows(GitHubTrouble.Slow::class.java) { http.send(Ask("GET", GitHubUrl.api("/user"), withinMs = 300)) }

        assertTrue((System.nanoTime() - begun) / 1_000_000 in 300..5_000)
        assertTrue("the connection is closed", drips.closed)
        val short = Ask("GET", GitHubUrl.api("/user")).withinMs
        assertTrue("$short", short <= 60_000)
        // As long a request as the backup sends, over a mobile network that takes 160 kbit/s.
        val long = Ask("POST", GitHubUrl.api("/user/repos"), body = Payload("application/json", ByteArray(1_000_000))).withinMs
        assertTrue("$long", long - short in 50_000..120_000)
    }

    /** The name was looked up for longer than the request had. */
    @Test
    fun `a request that was given up is not sent after all`() {
        val found = CountDownLatch(1)
        val looked = CountDownLatch(1)
        val slow = PlatformHttp { url ->
            found.await()
            FakeConnection(url).also {
                opened += it
                it.says(200, "{}")
                looked.countDown()
            }
        }

        assertThrows(GitHubTrouble.Slow::class.java) { slow.send(Ask("POST", GitHubUrl.api("/user/repos"), "ghu_synthetic", Payload("application/json", ByteArray(2)), withinMs = 100)) }
        found.countDown()
        looked.await()
        Thread.sleep(200)

        assertEquals(0, opened.single().taken.size())
    }

    private class FakeConnection(url: URL) : HttpURLConnection(url) {
        val sent = mutableMapOf<String, String>()
        val taken = ByteArrayOutputStream()

        /** There is no connection, for this reason. */
        var unreached: IOException? = null

        /** It ends while the body is sent, for this reason. */
        var cut: IOException? = null

        /** It ends before the answer, for this reason. */
        var fails: IOException? = null
        var ends: () -> Unit = {}
        var stream: InputStream = ByteArrayInputStream(ByteArray(0))
        val length: Long get() = fixedContentLengthLong
        private var told = emptyMap<String?, List<String>>()

        fun says(status: Int, body: String, vararg headers: Pair<String, String>) {
            responseCode = status
            stream = body.byteInputStream()
            told = mapOf<String?, List<String>>(null to listOf("HTTP/1.1 $status")) + headers.associate { (name, value) -> name to listOf(value) }
        }

        override fun connect() = unreached?.let { throw it } ?: Unit

        override fun disconnect() = ends()

        override fun usingProxy() = false

        override fun setRequestProperty(name: String, value: String) {
            sent[name] = value
        }

        override fun getResponseCode(): Int = fails?.let { throw it } ?: responseCode

        override fun getHeaderFields() = told

        override fun getInputStream(): InputStream = stream

        override fun getErrorStream(): InputStream = stream

        override fun getOutputStream(): OutputStream = taken.also {
            connect()
            cut?.let { throw it }
        }
    }
}
