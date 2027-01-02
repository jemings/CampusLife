package campuslife.android.github

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

/**
 * An address the app may send a request to or open in the browser. There is no other way to make one than these, so nothing
 * goes to a host that is not in [HOSTS], and nothing in the clear (D56).
 */
class GitHubUrl private constructor(val text: String, val host: String) {
    override fun toString(): String = text

    /** Where the Location [there] of a redirect from here leads; null as in [of]. */
    fun sentTo(there: String): GitHubUrl? = try {
        of(URI(text).resolve(there).toString())
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        /** GitHub's sign-in and pages. */
        const val WEB = "github.com"

        /** GitHub's REST API, and the one host that is given the user's token. */
        const val API = "api.github.com"

        /** Where GitHub's API sends who asks for all the files of a commit at once; the address it gives is good without a token. */
        const val FILES = "codeload.github.com"

        /** Every host the app speaks to. */
        val HOSTS: Set<String> = setOf(WEB, API, FILES)

        fun web(path: String): GitHubUrl = checkNotNull(of("https://$WEB$path")) { "no address of GitHub's pages: $path" }

        /** [name] as it stands in the path of an address, its slashes too. */
        fun inPath(name: String): String = URI(null, null, "/$name", null).rawPath.drop(1)

        /** [text] as the value of a parameter. */
        fun inQuery(text: String): String = URI(null, null, "/$text", null).rawPath.drop(1).replace("&", "%26").replace("+", "%2B").replace("=", "%3D")

        fun api(path: String): GitHubUrl = checkNotNull(of("https://$API$path")) { "no address of GitHub's API: $path" }

        /** The address [text] names, as GitHub gave it; null when it is not one of GitHub's over TLS. */
        fun of(text: String): GitHubUrl? {
            val uri = try {
                URI(text)
            } catch (_: URISyntaxException) {
                return null
            }
            val fits = uri.scheme == "https" && uri.host in HOSTS && uri.rawAuthority == uri.host && uri.rawFragment == null
            return if (fits) GitHubUrl(uri.toASCIIString(), uri.host) else null
        }
    }
}

/** What a request carries: [length] bytes, read from [open] as they are sent. */
class Payload(val type: String, val length: Long, val open: () -> InputStream) {
    constructor(type: String, bytes: ByteArray) : this(type, bytes.size.toLong(), { bytes.inputStream() })
}

/** One request, given up when its answer is not whole [withinMs] later: a long body has longer. The [token] is the user's, and goes to the API alone. */
class Ask(
    val method: String,
    val url: GitHubUrl,
    val token: String? = null,
    val body: Payload? = null,
    val withinMs: Long = LONGEST_MS + (body?.length ?: 0) / SLOWEST,
    /** Reads what was asked for as it comes, as far as it wants, on a thread of its own; [Answer.body] is empty then. GitHub may send such a request on to [GitHubUrl.FILES]. */
    val take: ((InputStream) -> Unit)? = null,
) {
    init {
        require(token == null || url.host == GitHubUrl.API) { "a token for ${url.host}" }
    }

    companion object {
        /** For a question and its short answer. */
        const val LONGEST_MS = 45_000L

        /** For all the files of a repository. One that stands still ends sooner, as every read does. */
        const val ARCHIVE_MS = 6 * 60 * 60_000L

        /** How many bytes a ms the slowest connection takes that is waited for. */
        private const val SLOWEST = 20
    }
}

/** What [Ask.take] throws when it can use no more of what comes, for a reason of its own. */
class NotTaken(cause: Throwable) : Exception("what came was not taken", cause)

/** What GitHub answered, whatever it says; [header] is asked for in lower case. */
class Answer(val status: Int, private val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers[name]
}

/** How the app speaks to GitHub: the connection, the backup and the restore alike, and the tests in its place. */
fun interface GitHubHttp {
    /** The answer, also one that refuses. Throws a [GitHubTrouble] when there is none. */
    fun send(ask: Ask): Answer
}

/**
 * The platform's client. A redirect is followed only where it stays on its host, or leads from the API to the files that were asked for,
 * and the request changes nothing; the token stays with the API. The platform counts
 * its own time for each read alone, and none for a name that is looked up, so a thread of its own does the asking and is left behind
 * when the time of the whole request is over.
 */
class PlatformHttp(private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }) : GitHubHttp {
    override fun send(ask: Ask): Answer {
        val asking = Asking(ask)
        thread(isDaemon = true, name = "github", block = asking::run)
        return asking.await()
    }

    /** One request, from the thread that asks to the one that waits. */
    private inner class Asking(private val ask: Ask) {
        private val done = CompletableFuture<Result<Answer>>()
        private var connection: HttpURLConnection? = null
        private var over = false

        fun run() {
            done.complete(runCatching { asked(ask, this) })
        }

        fun await(): Answer = try {
            done.get(ask.withinMs, TimeUnit.MILLISECONDS).getOrThrow()
        } catch (_: TimeoutException) {
            giveUp()
            throw GitHubTrouble.Slow()
        }

        /** Nothing is sent any more once it was given up. */
        @Synchronized
        fun opened(connection: HttpURLConnection) {
            if (over) throw IOException("given up")
            this.connection = connection
        }

        @Synchronized
        private fun giveUp() {
            over = true
            connection?.disconnect()
        }
    }

    private fun asked(ask: Ask, asking: Asking): Answer {
        var url = ask.url
        repeat(MOST_REDIRECTS + 1) {
            val answer = once(ask, url, asking)
            if (answer.status !in REDIRECTS) return answer
            val next = answer.header("location")?.let { url.sentTo(it) }
            val isOn = next != null && (next.host == url.host || ask.take != null && url.host == GitHubUrl.API && next.host == GitHubUrl.FILES)
            if (ask.method != "GET" || next == null || !isOn) throw GitHubTrouble.Strange("sent elsewhere by ${url.host}")
            url = next
        }
        throw GitHubTrouble.Strange("sent round by ${url.host}")
    }

    private fun once(ask: Ask, url: GitHubUrl, asking: Asking): Answer {
        var reached = false
        try {
            val connection = connect(URI(url.text).toURL()).also(asking::opened)
            try {
                connection.apply {
                    requestMethod = ask.method
                    instanceFollowRedirects = false
                    useCaches = false
                    connectTimeout = CONNECT_MS
                    readTimeout = READ_MS
                    setRequestProperty("User-Agent", "CampusLife")
                    if (url.host != GitHubUrl.FILES) setRequestProperty("Accept", if (url.host == GitHubUrl.API) "application/vnd.github+json" else "application/json")
                    if (url.host == GitHubUrl.API) {
                        setRequestProperty("X-GitHub-Api-Version", API_VERSION)
                        ask.token?.let { setRequestProperty("Authorization", "Bearer $it") }
                    }
                    ask.body?.let { body ->
                        doOutput = true
                        setRequestProperty("Content-Type", body.type)
                        // A body of a told length is sent once: the platform would send one it holds again, unasked, and a refresh
                        // token or a new repository counts each time.
                        setFixedLengthStreamingMode(body.length)
                    }
                    connect()
                    reached = true
                    ask.body?.let { body -> outputStream.use { out -> body.open().use { it.copyTo(out) } } }
                }
                val status = connection.responseCode
                val headers = connection.headerFields.entries.mapNotNull { (name, values) -> name?.let { it.lowercase() to values.last() } }.toMap()
                if (ask.take != null && status in 200..299) {
                    connection.inputStream.use(ask.take)
                    return Answer(status, headers, ByteArray(0))
                }
                val stream = if (status >= 400) connection.errorStream else connection.inputStream
                return Answer(status, headers, stream?.use(::whole) ?: ByteArray(0))
            } finally {
                connection.disconnect()
            }
        } catch (failure: IOException) {
            // The cause stays out: its text may hold what was sent or answered.
            throw if (reached) troubleOf(failure) else unreached(failure) ?: troubleOf(failure)
        }
    }

    private fun troubleOf(failure: IOException): GitHubTrouble = when (failure) {
        is SocketTimeoutException -> GitHubTrouble.Slow()
        is SSLException -> GitHubTrouble.NotTrusted()
        else -> GitHubTrouble.Offline()
    }

    /** What [failure] says while the connection is being made, if it is that there is none; the request goes only over one. */
    private fun unreached(failure: IOException): GitHubTrouble? = when (failure) {
        is UnknownHostException, is ConnectException, is NoRouteToHostException, is SocketTimeoutException -> GitHubTrouble.Unreached()
        else -> null
    }

    private fun whole(stream: InputStream): ByteArray {
        val taken = ByteArrayOutputStream()
        val part = ByteArray(16 * 1024)
        while (true) {
            val count = stream.read(part)
            if (count < 0) return taken.toByteArray()
            if (taken.size() + count > MOST_ANSWERED) throw GitHubTrouble.Strange("an answer longer than $MOST_ANSWERED bytes")
            taken.write(part, 0, count)
        }
    }

    private companion object {
        const val API_VERSION = "2026-03-10"
        const val CONNECT_MS = 15_000
        const val READ_MS = 30_000
        const val MOST_REDIRECTS = 3
        const val MOST_ANSWERED = 8 * 1024 * 1024
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}
