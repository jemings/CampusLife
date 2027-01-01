package campuslife.android.github

import android.util.Log
import campuslife.android.data.syncDirectory
import campuslife.android.data.writeWhole
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Keeps the [Connection] in [file], which no backup takes along. The tokens and an attempt's secrets are sealed by [sealer]; the
 * repository, and one that was asked for, are beside them in the clear, so that they are still known once the key is lost.
 */
class ConnectionFile(private val file: File, private val sealer: Sealer) {
    /** What was kept. A file that is there and no longer opens was a connection, and has to be made again. */
    fun read(): Connection {
        if (!file.exists()) return Connection.None
        return try {
            read(Json.parseToJsonElement(file.readText()).members())
        } catch (failure: IOException) {
            unreadable(failure)
        } catch (failure: IllegalArgumentException) {
            unreadable(failure)
        } catch (failure: GitHubTrouble) {
            unreadable(failure)
        }
    }

    private fun read(kept: JsonObject): Connection {
        val chosen = (kept[CHOSEN] as? JsonObject)?.let(::chosenOf)
        val wish = (kept[WISH] as? JsonObject)?.let { Wish(it.text(MARK), it.number(ACCOUNT_ID), it.text(NAME)) }
        val loose = kept.flagOrNull(LOOSE)
        val ended = loose?.let { Connection.MustRenew(chosen, it, wish) }
        val sealed = kept.textOrNull(SEALED) ?: return ended ?: throw GitHubTrouble.Strange("a connection of no known kind")
        val secret = opened(sealed)
        if (kept.flagOrNull(UNDER_WAY) == true) {
            // An attempt that no longer opens is given up: no tokens are lost with it.
            if (secret == null) return ended ?: Connection.None
            return Connection.UnderWay(Attempt(secret.text(STATE), secret.text(VERIFIER), secret.number(AT)), ended)
        }
        if (secret == null) return Connection.MustRenew(chosen, loose = true, wish)
        val tokens = Tokens(
            secret.text(ACCESS),
            secret.numberOrNull(ACCESS_UNTIL),
            secret.textOrNull(REFRESH),
            secret.numberOrNull(REFRESH_UNTIL),
            spent = secret.flag(SPENT),
        )
        return approved(tokens, chosen, loose ?: throw GitHubTrouble.Strange("a connection that does not say what is left of others"), wish)
    }

    /** Puts [connection] on disk in place of the one before, whole, before it returns. Throws [IOException] when it cannot. */
    fun write(connection: Connection) {
        if (connection == Connection.None) {
            if (file.exists() && !file.delete()) throw IOException("the connection was not deleted")
            syncDirectory(file.parentFile!!)
            return
        }
        val secret = when (connection) {
            is Connection.UnderWay -> plain(connection.attempt)
            else -> connection.tokens?.let(::plain)
        }
        val kept = buildJsonObject {
            connection.chosen?.let { chosen ->
                putJsonObject(CHOSEN) {
                    chosen.account?.let { put(ACCOUNT, it) }
                    put(ID, chosen.repository.id)
                    put(OWNER_ID, chosen.repository.ownerId)
                    put(NAME, chosen.repository.name)
                    put(MADE, chosen.repository.made)
                }
            }
            if (connection is Connection.UnderWay) put(UNDER_WAY, true)
            if (connection !is Connection.UnderWay || connection.renews != null) put(LOOSE, connection.loose)
            connection.wish?.let { wish ->
                putJsonObject(WISH) {
                    put(MARK, wish.mark)
                    put(ACCOUNT_ID, wish.account)
                    put(NAME, wish.name)
                }
            }
            secret?.let { put(SEALED, Base64.getEncoder().encodeToString(sealed(it.toString().encodeToByteArray()))) }
        }
        try {
            writeWhole(file, kept.toString())
        } catch (failure: IllegalStateException) {
            throw IOException("the connection was not replaced", failure)
        }
    }

    /** A key that no longer seals is made anew: it held nothing but what is being replaced. */
    private fun sealed(plain: ByteArray): ByteArray = try {
        sealer.seal(plain)
    } catch (_: GeneralSecurityException) {
        anew(plain)
    } catch (_: ProviderException) {
        anew(plain)
    }

    private fun anew(plain: ByteArray): ByteArray = try {
        sealer.renew()
        sealer.seal(plain)
    } catch (failure: GeneralSecurityException) {
        throw IOException("no key to seal with", failure)
    } catch (failure: ProviderException) {
        throw IOException("no key to seal with", failure)
    }

    private fun opened(sealed: String): JsonObject? = try {
        Json.parseToJsonElement(sealer.open(Base64.getDecoder().decode(sealed)).decodeToString()).members()
    } catch (failure: GeneralSecurityException) {
        notOpened(failure)
    } catch (failure: ProviderException) {
        notOpened(failure)
    } catch (failure: IllegalArgumentException) {
        notOpened(failure)
    } catch (failure: GitHubTrouble) {
        notOpened(failure)
    }

    /** The kind of [failure] alone: what a parser says can hold what it read. */
    private fun notOpened(failure: Exception): JsonObject? {
        Log.w(TAG, "what the key of the GitHub connection sealed does not open: ${failure.javaClass.simpleName}")
        return null
    }

    private fun unreadable(failure: Exception): Connection {
        Log.w(TAG, "the GitHub connection cannot be read: ${failure.javaClass.simpleName}")
        return Connection.MustRenew(null, loose = true)
    }

    private fun chosenOf(kept: JsonObject) =
        Chosen(kept.textOrNull(ACCOUNT), Repository(kept.number(ID), kept.number(OWNER_ID), kept.text(NAME), kept.flag(MADE)))

    private fun plain(attempt: Attempt): JsonObject = buildJsonObject {
        put(STATE, attempt.state)
        put(VERIFIER, attempt.verifier)
        put(AT, attempt.atMs)
    }

    private fun plain(tokens: Tokens): JsonObject = buildJsonObject {
        put(ACCESS, tokens.access)
        tokens.accessUntilMs?.let { put(ACCESS_UNTIL, it) }
        tokens.refresh?.let { put(REFRESH, it) }
        tokens.refreshUntilMs?.let { put(REFRESH_UNTIL, it) }
        put(SPENT, tokens.spent)
    }

    private companion object {
        const val TAG = "ConnectionFile"
        const val CHOSEN = "chosen"
        const val ACCOUNT = "account"
        const val ID = "id"
        const val OWNER_ID = "owner_id"
        const val NAME = "name"
        const val MADE = "made"
        const val LOOSE = "loose"
        const val WISH = "wish"
        const val MARK = "mark"
        const val ACCOUNT_ID = "account_id"
        const val UNDER_WAY = "under_way"
        const val SEALED = "sealed"
        const val STATE = "state"
        const val VERIFIER = "verifier"
        const val AT = "at_ms"
        const val ACCESS = "access"
        const val ACCESS_UNTIL = "access_until_ms"
        const val REFRESH = "refresh"
        const val REFRESH_UNTIL = "refresh_until_ms"
        const val SPENT = "spent"
    }
}
