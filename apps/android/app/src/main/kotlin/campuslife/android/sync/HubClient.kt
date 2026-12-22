package campuslife.android.sync

import campuslife.android.data.isSha256
import campuslife.wire.CONTRACT_VERSION
import campuslife.wire.ChangesPage
import campuslife.wire.DeviceStatus
import campuslife.wire.ErrorBody
import campuslife.wire.ErrorCode
import campuslife.wire.HubInfo
import campuslife.wire.MutationResults
import campuslife.wire.PairResponse
import campuslife.wire.StoredBlob
import campuslife.wire.UploadRequest
import campuslife.wire.UploadSession
import campuslife.wire.wireJson
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.KSerializer
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody

/** What the Hub answered to one call: the operation's value, or the error it refused with. */
sealed interface Answer<out T> {
    data class Ok<T>(val value: T) : Answer<T>

    /** [error] is null when the body is not a common/error. */
    data class Refused(val status: Int, val error: ErrorBody?) : Answer<Nothing> {
        val code: ErrorCode? get() = error?.code
    }
}

/** What GET /v1/blobs/{sha} sends: [body], the Blob's bytes from [start] on, of a Blob of [size] bytes in all. */
class BlobBytes(val start: Long, val size: Long, val body: InputStream)

/** A call that brought back no answer of the paired Hub. */
sealed class HubTrouble(message: String, cause: Throwable? = null) : IOException(message, cause) {
    /** No connection, or an answer without CampusLife-Hub-Id, such as the 502 tailscale serve sends while the Hub is down. */
    class NotReached(message: String, cause: Throwable? = null) : HubTrouble(message, cause)

    /** The answer came from a Hub other than the one this device paired with (D3). */
    class OtherHub(val hubId: String) : HubTrouble("answered by Hub $hubId")

    /** A success whose body is not what the operation returns. */
    class Unreadable(message: String, cause: Throwable) : HubTrouble(message, cause)
}

/**
 * The sync operations of openapi/sync.yaml, as the Device paired with Hub [hubId] at [base] calls them with [token].
 * Every request carries CampusLife-Contract; GET /v1/changes and POST /v1/mutations also carry the base epoch (D24).
 */
class HubClient(
    private val base: HttpUrl,
    val hubId: String,
    private val token: String,
    private val http: OkHttpClient,
    /** Told the Date of each answer of the paired Hub. */
    private val onDate: (Instant) -> Unit = {},
) {
    /** What opening an upload found: the Blob already stored, or the session to send chunks to. */
    sealed interface Opened {
        data class Stored(val blob: StoredBlob) : Opened

        data class Session(val session: UploadSession) : Opened
    }

    fun hub(): Answer<HubInfo> = send(at("v1/hub").get()) { _, text -> read(HubInfo.serializer(), text) }

    /**
     * POST /v1/devices/me/token: another token for this Device. The one sent keeps working until the new one is first
     * used; asking again gives another and ends the one not used yet (D23).
     */
    fun reissue(): Answer<PairResponse> =
        send(at("v1/devices/me/token").post(ByteArray(0).toRequestBody())) { _, text -> read(PairResponse.serializer(), text) }

    fun openUpload(sha256: String, size: Long): Answer<Opened> =
        send(at("v1/blobs/uploads").post(json(UploadRequest.serializer(), UploadRequest(sha256, size)))) { status, text ->
            if (status == CREATED) {
                Opened.Session(read(UploadSession.serializer(), text))
            } else {
                Opened.Stored(read(StoredBlob.serializer(), text))
            }
        }

    fun putChunk(sha256: String, index: Long, bytes: ByteArray): Answer<Unit> =
        send(at("v1/blobs/uploads/$sha256/chunks/$index").put(bytes.toRequestBody(OCTETS))) { _, _ -> }

    /** The Hub hashes the whole Blob before it answers, so the wait grows with [size]. */
    fun finalize(sha256: String, size: Long): Answer<StoredBlob> =
        send(at("v1/blobs/uploads/$sha256/finalize").post(ByteArray(0).toRequestBody()), finalizeTimeout(size)) { _, text ->
            read(StoredBlob.serializer(), text)
        }

    /** [bodies] are Mutation JSON texts as queued, sent unchanged so a resend is the same Mutation (D4). */
    fun mutations(epoch: String, bodies: List<String>): Answer<MutationResults> {
        val batch = bodies.joinToString(",", prefix = "{\"mutations\":[", postfix = "]}")
        return send(at("v1/mutations").header(EPOCH, epoch).post(batch.toRequestBody(JSON))) { _, text ->
            read(MutationResults.serializer(), text)
        }
    }

    fun changes(epoch: String, since: Long, limit: Int = PAGE_ROWS): Answer<ChangesPage> {
        val url = base.newBuilder()
            .addPathSegments("v1/changes")
            .addQueryParameter("since", since.toString())
            .addQueryParameter("limit", limit.toString())
            .build()
        return send(Request.Builder().url(url).header(EPOCH, epoch).get()) { _, text -> read(ChangesPage.serializer(), text) }
    }

    /**
     * GET /v1/blobs/{sha256} from byte [from] on (D7, D22): [take] reads the bytes as they come, while the answer is
     * open, and its value is the answer's. Without If-None-Match, since a Blob never changes under its sha256. A
     * refusal is read as a common/error; 416 means [from] is at or past the end. An IOException [take] lets out is a
     * connection lost on the way, so [take] keeps its own write failures in what it returns. [sha256] is 64 lowercase hex
     * characters, never a path.
     */
    fun <T> blob(sha256: String, from: Long, take: (BlobBytes) -> T): Answer<T> {
        require(isSha256(sha256)) { "not a sha256: $sha256" }
        val builder = at("v1/blobs/$sha256").get()
        if (from > 0) builder.header("Range", "bytes=$from-")
        return exchange(builder, null) { response, what ->
            if (!response.isSuccessful) return@exchange Answer.Refused(response.code, errorOf(response.body.string()))
            val bytes = when (response.code) {
                OK -> BlobBytes(0, response.body.contentLength(), response.body.byteStream())
                PARTIAL -> contentRange(response.header("Content-Range"))
                    ?.let { (start, size) -> BlobBytes(start, size, response.body.byteStream()) }
                    ?: throw HubTrouble.Unreadable("$what: 206 without a Content-Range", IllegalArgumentException(response.header("Content-Range")))
                else -> throw HubTrouble.Unreadable("$what: ${response.code}", IllegalArgumentException("not 200 or 206"))
            }
            if (bytes.size < bytes.start) throw HubTrouble.Unreadable("$what: no length", IllegalArgumentException("size ${bytes.size}"))
            Answer.Ok(take(bytes))
        }
    }

    fun status(status: DeviceStatus): Answer<Unit> =
        send(at("v1/devices/me/status").post(json(DeviceStatus.serializer(), status))) { _, _ -> }

    private fun at(path: String): Request.Builder = Request.Builder().url(base.newBuilder().addPathSegments(path).build())

    /** [read] turns a success's status and body into the operation's value; a refusal is read as a common/error. */
    private fun <T> send(builder: Request.Builder, readTimeout: Duration? = null, read: (Int, String) -> T): Answer<T> =
        exchange(builder, readTimeout) { response, what ->
            val text = response.body.string()
            if (!response.isSuccessful) return@exchange Answer.Refused(response.code, errorOf(text))
            try {
                Answer.Ok(read(response.code, text))
            } catch (unreadable: IllegalArgumentException) {
                throw HubTrouble.Unreadable("$what: ${unreadable.message}", unreadable)
            }
        }

    /**
     * Sends [builder] with the contract version and the token, and gives [handle] an answer of the paired Hub while it
     * is open. An answer without CampusLife-Hub-Id, and an IOException on the way, are [HubTrouble.NotReached].
     */
    private fun <T> exchange(builder: Request.Builder, readTimeout: Duration?, handle: (Response, String) -> Answer<T>): Answer<T> {
        val request = builder
            .header(CONTRACT, CONTRACT_VERSION.toString())
            .header("Authorization", "Bearer $token")
            .build()
        val client = readTimeout?.let { http.newBuilder().readTimeout(it).build() } ?: http
        val what = "${request.method} ${request.url.encodedPath}"
        try {
            client.newCall(request).execute().use { response ->
                response.headers.getDate("Date")?.let { onDate(it.toInstant()) }
                val from = response.header(HUB_ID) ?: throw HubTrouble.NotReached("$what: ${response.code} without $HUB_ID")
                if (from != hubId) throw HubTrouble.OtherHub(from)
                return handle(response, what)
            }
        } catch (trouble: HubTrouble) {
            throw trouble
        } catch (failed: IOException) {
            throw HubTrouble.NotReached("$what: ${failed.message}", failed)
        }
    }

    companion object {
        const val CONTRACT = "CampusLife-Contract"
        const val EPOCH = "CampusLife-Epoch"
        const val HUB_ID = "CampusLife-Hub-Id"

        /** The most rows a changes page holds (sync/changes_query). */
        const val PAGE_ROWS = 500

        private const val OK = 200
        private const val CREATED = 201
        private const val PARTIAL = 206
        private val CONTENT_RANGE = Regex("bytes ([0-9]{1,19})-[0-9]{1,19}/([0-9]{1,19})")
        private val JSON = "application/json".toMediaType()
        private val OCTETS = "application/octet-stream".toMediaType()

        /** A finalize waits half a minute, and a second more for every 10 MB the Hub hashes. */
        fun finalizeTimeout(size: Long): Duration = Duration.ofSeconds(30).plusMillis(size / 10_000)

        /** The first byte and the Blob's size of a 206's Content-Range (blob/download_response_headers); null otherwise. */
        internal fun contentRange(header: String?): Pair<Long, Long>? {
            val (start, size) = header?.let(CONTENT_RANGE::matchEntire)?.destructured ?: return null
            return (start.toLongOrNull() ?: return null) to (size.toLongOrNull() ?: return null)
        }

        /** SerializationException, which a body that is not a common/error throws, is an IllegalArgumentException. */
        internal fun errorOf(text: String): ErrorBody? = try {
            wireJson.decodeFromString(ErrorBody.serializer(), text)
        } catch (unreadable: IllegalArgumentException) {
            null
        }

        private fun <T> read(serializer: KSerializer<T>, text: String): T = wireJson.decodeFromString(serializer, text)

        private fun <T> json(serializer: KSerializer<T>, value: T) =
            wireJson.encodeToString(serializer, value).toRequestBody(JSON)
    }
}
