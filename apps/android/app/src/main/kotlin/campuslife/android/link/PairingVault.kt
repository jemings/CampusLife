package campuslife.android.link

import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * The link this device keeps with its Hub, in one file sealed by [sealer] (decision 12). A file the key no longer
 * opens, as after the app's files came to another device, reads as no link: the device pairs again.
 */
class PairingVault(private val file: File, private val sealer: Sealer) {
    /**
     * [pendingToken] is the last token POST /v1/devices/me/token gave; [token] is kept until a request with it goes
     * through, which ends [token] on the Hub (D23).
     */
    data class Record(
        val hubUrl: HttpUrl,
        val hubId: String,
        val deviceId: String,
        val token: String,
        val pendingToken: String? = null,
    ) {
        /** The token every request carries: the last one the Hub gave. */
        val latest: String get() = pendingToken ?: token

        override fun toString(): String = "Record(hubUrl=$hubUrl, hubId=$hubId, deviceId=$deviceId)"
    }

    /** Null when there is no link, and when the file cannot be read or opened: the Keystore fails as ProviderException. */
    @Synchronized
    fun read(): Record? {
        if (!file.exists()) return null
        return try {
            decode(Json.parseToJsonElement(sealer.open(file.readBytes()).decodeToString()).jsonObject)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /**
     * Replaces the file whole: a write cut short leaves the record there was. A key the Keystore fails to seal with
     * throws, and the record there was stays, still under its key.
     */
    @Synchronized
    fun write(record: Record) {
        val sealed = sealer.seal(plain(record))
        file.rewrite { it.write(sealed) }
    }

    /**
     * The record of a new pairing, replacing whatever record there was. A key the Keystore fails to seal with is
     * renewed once and the record sealed under the new one (#3 PR8 decision Q2): the Hub has paired a Device already,
     * and this record is all that can reach it. The record there was no longer opens once the key is renewed; if the
     * new key fails too, this throws and there is no record left.
     */
    @Synchronized
    fun replace(record: Record) {
        val plain = plain(record)
        val sealed = try {
            sealer.seal(plain)
        } catch (_: GeneralSecurityException) {
            sealer.renew()
            sealer.seal(plain)
        } catch (_: ProviderException) {
            sealer.renew()
            sealer.seal(plain)
        }
        file.rewrite { it.write(sealed) }
    }

    private fun plain(record: Record): ByteArray = encode(record).toString().encodeToByteArray()

    /**
     * POST /v1/devices/me/token, sent with [used], answered [token]. The request went through, so [used] is the token
     * now, and [token] the one to use; one given before and never used no longer works.
     */
    @Synchronized
    fun reissued(used: String, token: String) {
        val record = read() ?: return
        if (used != record.token && used != record.pendingToken) return
        write(record.copy(token = used, pendingToken = token))
    }

    /** A request with [token] went through: if it was the pending token, it is the token and the one before goes. */
    @Synchronized
    fun worked(token: String) {
        val record = read() ?: return
        if (token == record.pendingToken) write(record.copy(token = token, pendingToken = null))
    }

    private fun encode(record: Record): JsonObject = buildJsonObject {
        put(HUB_URL, record.hubUrl.toString())
        put(HUB_ID, record.hubId)
        put(DEVICE_ID, record.deviceId)
        put(TOKEN, record.token)
        record.pendingToken?.let { put(PENDING_TOKEN, it) }
    }

    /** Throws IllegalArgumentException when [members] is not a record this class wrote. */
    private fun decode(members: JsonObject): Record {
        fun text(name: String) = requireNotNull(members[name]) { "no $name" }.jsonPrimitive.content
        return Record(
            hubUrl = text(HUB_URL).toHttpUrl(),
            hubId = text(HUB_ID),
            deviceId = text(DEVICE_ID),
            token = text(TOKEN),
            pendingToken = members[PENDING_TOKEN]?.jsonPrimitive?.content,
        )
    }

    private companion object {
        const val HUB_URL = "hub_url"
        const val HUB_ID = "hub_id"
        const val DEVICE_ID = "device_id"
        const val TOKEN = "token"
        const val PENDING_TOKEN = "pending_token"
    }
}
