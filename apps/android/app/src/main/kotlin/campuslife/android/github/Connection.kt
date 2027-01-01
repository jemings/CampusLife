package campuslife.android.github

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** How this phone stands with GitHub. There is one of these, kept by [ConnectionFile], and nothing beside it says the same. */
sealed interface Connection {
    data object None : Connection

    /** The user is at GitHub to approve [attempt], in place of the connection that ended, [renews], if there was one. */
    data class UnderWay(val attempt: Attempt, val renews: MustRenew?) : Connection

    /** Approved, and no repository chosen yet. */
    data class Unchosen(val tokens: Tokens) : Connection

    data class Connected(val tokens: Tokens, val chosen: Chosen) : Connection

    /**
     * The approval ended or can no longer be read: only the user can give another. [loose] is that GitHub may still take the
     * tokens this phone no longer has, as nobody could tell it that they ended.
     */
    data class MustRenew(val chosen: Chosen?, val loose: Boolean) : Connection
}

/** What the user approved with [tokens], for the repository [chosen] if there is one yet. */
fun approved(tokens: Tokens, chosen: Chosen?): Connection = if (chosen == null) Connection.Unchosen(tokens) else Connection.Connected(tokens, chosen)

/** What an approval renews, whatever became of the one before. */
val Connection.chosen: Chosen?
    get() = when (this) {
        is Connection.UnderWay -> renews?.chosen
        is Connection.Connected -> chosen
        is Connection.MustRenew -> chosen
        Connection.None, is Connection.Unchosen -> null
    }

val Connection.tokens: Tokens?
    get() = when (this) {
        is Connection.Unchosen -> tokens
        is Connection.Connected -> tokens
        Connection.None, is Connection.UnderWay, is Connection.MustRenew -> null
    }

/** The connection that ended and was not made again yet. */
val Connection.ended: Connection.MustRenew?
    get() = this as? Connection.MustRenew ?: (this as? Connection.UnderWay)?.renews

/** The [repository] backed up to, and the name of the [account] the present tokens are of: null until they have been asked for it. */
data class Chosen(val account: String?, val repository: Repository)

/**
 * A repository as the app remembers it: by [id], as a [name] (with its owner's) changes. [made] is that the app made it, which a
 * backup's `made_repository_id` says (D54).
 */
data class Repository(val id: Long, val ownerId: Long, val name: String, val made: Boolean)

/** What the user's approval gave. The times are this phone's, and only a hint: GitHub decides what has ended. */
class Tokens(val access: String, val accessUntilMs: Long?, val refresh: String?, val refreshUntilMs: Long?) {
    override fun toString(): String = "Tokens"

    override fun equals(other: Any?): Boolean =
        other is Tokens && access == other.access && accessUntilMs == other.accessUntilMs && refresh == other.refresh && refreshUntilMs == other.refreshUntilMs

    override fun hashCode(): Int = access.hashCode()
}

/** One go at an approval, made at [atMs]: what GitHub has to bring back, and what shows GitHub that it was this app that asked. */
class Attempt(val state: String, val verifier: String, val atMs: Long) {
    /** The PKCE challenge, S256. */
    val challenge: String get() = text(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    fun isOf(state: String): Boolean = MessageDigest.isEqual(state.toByteArray(), this.state.toByteArray())

    /** A clock put back or far on since makes an attempt late as well: the user presses once more. */
    fun isLate(nowMs: Long): Boolean = nowMs - atMs !in -LONGEST_MS..LONGEST_MS

    override fun toString(): String = "Attempt"

    override fun equals(other: Any?): Boolean = other is Attempt && state == other.state && verifier == other.verifier && atMs == other.atMs

    override fun hashCode(): Int = state.hashCode()

    companion object {
        /** Time to sign in with a second step, or to make an account. */
        private const val LONGEST_MS = 60 * 60 * 1000L

        fun made(random: SecureRandom, atMs: Long): Attempt = Attempt(secret(random), secret(random), atMs)

        private fun secret(random: SecureRandom): String = text(ByteArray(32).also(random::nextBytes))

        private fun text(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
