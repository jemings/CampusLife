package campuslife.android.github

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/** How this phone stands with GitHub. There is one of these, kept by [ConnectionFile], and nothing beside it says the same. */
sealed interface Connection {
    /** GitHub may still take tokens that this phone does not have, as nobody could tell it that they ended. Only the user's end of the connection settles it. */
    val loose: Boolean

    /** The repository GitHub was asked to make, until it is known what became of that. */
    val wish: Wish?

    data object None : Connection {
        override val loose get() = false
        override val wish get() = null
    }

    /** The user is at GitHub to approve [attempt], in place of the connection that ended, [renews], if there was one. */
    data class UnderWay(val attempt: Attempt, val renews: MustRenew?) : Connection {
        override val loose get() = renews?.loose ?: false
        override val wish get() = renews?.wish
    }

    /** Approved, and no repository chosen yet. */
    data class Unchosen(val tokens: Tokens, override val loose: Boolean = false, override val wish: Wish? = null) : Connection

    data class Connected(val tokens: Tokens, val chosen: Chosen, override val loose: Boolean = false, override val wish: Wish? = null) : Connection

    /** The approval ended, can no longer be read or never arrived: only the user can give another. */
    data class MustRenew(val chosen: Chosen?, override val loose: Boolean, override val wish: Wish? = null) : Connection
}

/** What the user approved with [tokens], for the repository [chosen] if there is one yet. */
fun approved(tokens: Tokens, chosen: Chosen?, loose: Boolean, wish: Wish?): Connection =
    if (chosen == null) Connection.Unchosen(tokens, loose, wish) else Connection.Connected(tokens, chosen, loose, wish)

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

/** One repository the user asked for, called [name] in the account of the number [account]. GitHub keeps [mark] with it, which nothing else has. */
data class Wish(val mark: String, val account: Long, val name: String) {
    companion object {
        fun made(account: Long, name: String) = Wish(UUID.randomUUID().toString(), account, name)
    }
}

/**
 * What the user's approval gave. The times are this phone's, and only a hint: GitHub decides what has ended. [spent] is that
 * [refresh] was sent and no answer came: GitHub may have given others in place of these.
 */
class Tokens(val access: String, val accessUntilMs: Long?, val refresh: String?, val refreshUntilMs: Long?, val spent: Boolean = false) {
    fun spent(): Tokens = Tokens(access, accessUntilMs, refresh, refreshUntilMs, spent = true)

    override fun toString(): String = "Tokens"

    override fun equals(other: Any?): Boolean =
        other is Tokens && access == other.access && accessUntilMs == other.accessUntilMs && refresh == other.refresh &&
            refreshUntilMs == other.refreshUntilMs && spent == other.spent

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
