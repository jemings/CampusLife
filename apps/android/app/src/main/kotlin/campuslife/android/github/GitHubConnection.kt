package campuslife.android.github

import android.util.Log
import java.io.IOException
import java.net.URLEncoder
import java.security.SecureRandom
import java.time.Clock
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray

/** What is done with GitHub under the user's approval, for the [Repositories], the backup and the restore alike. */
interface Approval {
    fun now(): Connection

    /**
     * Sends what [ask] makes of the user's token, and once more with a new one if GitHub no longer takes it. Throws
     * [GitHubTrouble.Ended] when only the user can go on, and the connection then says so.
     */
    fun send(ask: (token: String) -> Ask): Answer

    /** Whose the present tokens are, asked of GitHub where that is not known. */
    fun account(): String

    /** The chosen repository as it is called now, if it is [repository] still; what is chosen after that. */
    fun renamed(repository: Long, name: String): Chosen?

    /** The user chose [chosen], and no longer waits for one that was asked for before. */
    fun choose(chosen: Chosen)

    /** Writes down the [wish] that GitHub is asked for next, in place of one before. */
    fun wish(wish: Wish)

    /** It is known what became of [wish]. */
    fun settled(wish: Wish)
}

/**
 * The user's approval at GitHub, from the press to its end (D56): asking for it, taking it, keeping it fresh and giving it up.
 * [secret] is the GitHub App's client secret, which only a released app has. Everything here waits for the network or the disk, so
 * none of it is for the main thread.
 */
class GitHubConnection(
    private val http: GitHubHttp,
    private val file: ConnectionFile,
    private val secret: String,
    private val clock: Clock,
    private val random: SecureRandom = SecureRandom(),
) : Approval {
    /** One change of [current] and the file at a time. */
    private val lock = Any()

    /** One refresh of an approval at a time, its request included: GitHub ends both tokens once the refresh token is used. */
    @Volatile
    private var refreshing = ReentrantLock()
    private val current = MutableStateFlow<Connection?>(null)

    /** Counts the connections the user ended. */
    private var ends = 0

    /** Null until [now] has read it. */
    val state: StateFlow<Connection?> = current.asStateFlow()

    override fun now(): Connection = synchronized(lock) { current.value ?: file.read().also { current.value = it } }

    /** The user gives up the approval under way, and what was to be made under it. */
    fun cancel() = synchronized(lock) {
        val from = now()
        if (from is Connection.UnderWay) put(from.takenBack())
    }

    enum class Returned { APPROVED, DECLINED, LATE, NOT_OURS }

    /** Whether [address] brings the approval that is waited for, which [returned] then asks GitHub to exchange. */
    fun awaits(address: String): Boolean {
        val from = now() as? Connection.UnderWay ?: return false
        val back = ComingBack.of(address)
        return back is ComingBack.Approved && from.attempt.isOf(back.state) && !from.attempt.isLate(clock.millis())
    }

    /**
     * Takes what the browser came back with, [address]. Only the answer to the attempt under way counts, and that once: the attempt
     * is gone from the disk before GitHub is asked for the tokens. Throws a [GitHubTrouble] when that fails.
     */
    fun returned(address: String): Returned = synchronized(lock) {
        val from = now()
        val back = ComingBack.of(address)
        if (from !is Connection.UnderWay || back == null || !from.attempt.isOf(back.state)) return Returned.NOT_OURS
        if (from.attempt.isLate(clock.millis())) {
            put(from.before())
            return Returned.LATE
        }
        when (back) {
            is ComingBack.Refused -> {
                val isTheUser = back.error == "access_denied"
                put(if (isTheUser) from.takenBack() else from.before())
                if (isTheUser) Returned.DECLINED else throw refusal(back.error)
            }
            is ComingBack.Approved -> {
                val tokens = exchanged(back, from)
                // Another account may have approved this time.
                val failure = failureOf { put(approved(tokens, from.chosen?.copy(account = null), from.loose, from.wish)) }
                if (failure != null) throw notKept(tokens, failure, instead = null, otherwise = from.before())
                Returned.APPROVED
            }
        }
    }

    /** The tokens for the code of [back]. Until GitHub has answered, they may be there and nobody have them, also for the process that comes after. */
    private fun exchanged(back: ComingBack.Approved, from: Connection.UnderWay): Tokens {
        put(Connection.MustRenew(from.chosen, loose = true, from.wish))
        try {
            return asked("code" to back.code, "redirect_uri" to ComingBack.ADDRESS, "code_verifier" to from.attempt.verifier)
        } catch (no: Refusal) {
            putIfItCan(from.before())
            throw no.why
        } catch (failure: GitHubTrouble) {
            if (!failure.mayBeDone) putIfItCan(from.before())
            throw failure
        }
    }

    /**
     * The present connection for a work of many steps: once the user has ended it, each request and each change that work still
     * makes throws [GitHubTrouble.Ended], and none touches the connection that was made since.
     */
    fun held(): Held = synchronized(lock) { Held(ends) }

    inner class Held internal constructor(private val end: Int) : Approval {
        private fun <T> still(step: GitHubConnection.() -> T): T = synchronized(lock) {
            if (end != ends) throw GitHubTrouble.Ended()
            this@GitHubConnection.step()
        }

        /**
         * Begins an approval and says where the user gives it. One begun before no longer counts. There is no other way to begin one,
         * so that none comes of a press which the user has ended.
         */
        fun begin(): GitHubUrl = still {
            val from = now()
            check(from.tokens == null) { "an approval is asked for over one that holds" }
            val attempt = Attempt.made(random, clock.millis())
            put(Connection.UnderWay(attempt, from.ended))
            GitHubUrl.web(
                "/login/oauth/authorize?" + form(
                    "client_id" to CLIENT_ID,
                    "redirect_uri" to ComingBack.ADDRESS,
                    "state" to attempt.state,
                    "code_challenge" to attempt.challenge,
                    "code_challenge_method" to "S256",
                ),
            )
        }

        override fun now(): Connection = still { now() }

        override fun send(ask: (token: String) -> Ask): Answer = send(end, ask)

        override fun account(): String = account(end)

        override fun renamed(repository: Long, name: String): Chosen? = still { renamed(repository, name) }

        override fun choose(chosen: Chosen) = still { choose(chosen) }

        override fun wish(wish: Wish) = still { wish(wish) }

        override fun settled(wish: Wish) = still { settled(wish) }
    }

    override fun send(ask: (token: String) -> Ask): Answer = send(synchronized(lock) { ends }, ask)

    private fun send(end: Int, ask: (token: String) -> Ask): Answer {
        val first = usable(end)
        val answer = http.send(ask(first.access))
        if (answer.status != 401) return answer
        val second = refreshed(end, first)
        val again = http.send(ask(second.access))
        if (again.status == 401) throw ended(second, loose = true)
        return again
    }

    override fun account(): String = account(synchronized(lock) { ends })

    private fun account(end: Int): String {
        val before = now()
        before.chosen?.account?.let { return it }
        val name = send(end) { Ask("GET", GitHubUrl.api("/user"), it) }.done().json().members().text("login")
        synchronized(lock) {
            val now = now()
            // Not of the tokens that another approval brought meanwhile.
            if (now is Connection.Connected && now.tokens.access == before.tokens?.access) put(now.copy(chosen = now.chosen.copy(account = name)))
        }
        return name
    }

    override fun renamed(repository: Long, name: String): Chosen? = synchronized(lock) {
        val from = now()
        if (from is Connection.Connected && from.chosen.repository.id == repository && from.chosen.repository.name != name) {
            put(from.copy(chosen = from.chosen.copy(repository = from.chosen.repository.copy(name = name))))
        }
        now().chosen
    }

    override fun choose(chosen: Chosen) = synchronized(lock) {
        val from = now()
        put(Connection.Connected(from.tokens ?: throw GitHubTrouble.Ended(), chosen, from.loose))
    }

    override fun wish(wish: Wish) = synchronized(lock) {
        when (val from = now()) {
            is Connection.Unchosen -> put(from.copy(wish = wish))
            is Connection.Connected -> put(from.copy(wish = wish))
            else -> throw GitHubTrouble.Ended()
        }
    }

    override fun settled(wish: Wish) = synchronized(lock) {
        val from = now()
        if (from.wish != wish) return
        when (from) {
            is Connection.Unchosen -> put(from.copy(wish = null))
            is Connection.Connected -> put(from.copy(wish = null))
            is Connection.MustRenew -> put(from.copy(wish = null))
            is Connection.UnderWay, Connection.None -> Unit
        }
    }

    /** What still works at GitHub after an approval was given up here: nothing, or perhaps the tokens, until these times if they are known. */
    sealed interface Left {
        data object Nothing : Left

        data class Valid(val accessUntilMs: Long?, val refreshUntilMs: Long?) : Left
    }

    /**
     * Deletes the tokens here, whatever GitHub does, and then has GitHub end them. It waits for that one request and no other: a
     * refresh under way finds the connection gone, and ends what it gets.
     */
    fun disconnect(): Left {
        // A process that dies before GitHub has answered leaves word that it may not know.
        val between = Connection.MustRenew(null, loose = true)
        val from: Connection
        val failure: IOException?
        synchronized(lock) {
            from = now()
            ends++
            // The approval that comes after this one does not wait for what this one still asks.
            refreshing = ReentrantLock()
            failure = if (from.tokens != null && failureOf { put(between) } == null) null else failureOf { put(Connection.None) }
        }
        val tokens = from.tokens
        val holds = tokens?.takeUnless(::revoked)
        val left = when {
            from.loose || tokens?.spent == true -> Left.Valid(null, null)
            holds != null -> Left.Valid(holds.accessUntilMs, holds.refreshUntilMs)
            else -> Left.Nothing
        }
        failure?.let { throw it }
        synchronized(lock) { if (now() === between) put(Connection.None) }
        return left
    }

    private fun failureOf(step: () -> Unit): IOException? = try {
        step()
        null
    } catch (failure: IOException) {
        failure
    }

    /** Whether GitHub took the word that [tokens] end. It takes that only without a token. */
    private fun revoked(tokens: Tokens): Boolean {
        val body = buildJsonObject {
            putJsonArray("credentials") {
                add(tokens.access)
                tokens.refresh?.let { add(it) }
            }
        }
        return try {
            http.send(Ask("POST", GitHubUrl.api("/credentials/revoke"), body = jsonOf(body))).done()
            true
        } catch (failure: GitHubTrouble) {
            Log.w(TAG, "GitHub was not told of the end of an approval", failure)
            false
        }
    }

    /** The present tokens, if the connection is still the one from before the next [end]. */
    private fun tokens(end: Int): Tokens = synchronized(lock) { now().tokens.takeIf { end == ends } } ?: throw GitHubTrouble.Ended()

    private fun usable(end: Int): Tokens {
        val tokens = tokens(end)
        val over = tokens.accessUntilMs?.let { it - clock.millis() < SOON_MS } ?: false
        return if (over && tokens.refresh != null) refreshed(end, tokens) else tokens
    }

    /** New tokens in place of [before], unless another request has got them already. They are on the disk before anybody has them. */
    private fun refreshed(end: Int, before: Tokens): Tokens = refreshing.withLock {
        val held = tokens(end)
        if (held.access != before.access) return held
        val refresh = held.refresh ?: throw ended(held, loose = false)
        // Until GitHub has answered, these may have ended and others be there, also for the process that comes after.
        keep(held.spent())
        val fresh = try {
            asked("grant_type" to "refresh_token", "refresh_token" to refresh)
        } catch (no: Refusal) {
            if (no.why is GitHubTrouble.Ended) throw ended(held, loose = held.spent)
            keep(held)
            throw no.why
        } catch (failure: GitHubTrouble) {
            if (!failure.mayBeDone) keep(held)
            throw failure
        }
        val failure = failureOf {
            val gone = synchronized(lock) {
                val from = now()
                (from.tokens?.access != held.access).also { if (!it) put(approved(fresh, from.chosen, from.loose, from.wish)) }
            }
            // The user disconnected meanwhile.
            if (gone) {
                revoked(fresh)
                throw GitHubTrouble.Ended()
            }
        }
        if (failure != null) throw notKept(fresh, failure, instead = held, otherwise = now().let { Connection.MustRenew(it.chosen, it.loose, it.wish) })
        fresh
    }

    /** Has the connection hold [tokens] in place of the same ones marked otherwise. Throws when it is theirs no more. */
    private fun keep(tokens: Tokens) = synchronized(lock) {
        val from = now()
        if (from.tokens?.access != tokens.access) throw GitHubTrouble.Ended()
        putIfItCan(approved(tokens, from.chosen, from.loose, from.wish))
    }

    /**
     * Tokens the disk did not take are given up at GitHub too. What is left in place of a connection with the tokens [instead] is
     * [otherwise], or word that GitHub may still take them; one the user ended meanwhile stays ended.
     */
    private fun notKept(fresh: Tokens, failure: IOException, instead: Tokens?, otherwise: Connection): GitHubTrouble.NotKept {
        Log.w(TAG, "the new tokens were not stored", failure)
        val left = if (revoked(fresh)) Left.Nothing else Left.Valid(fresh.accessUntilMs, fresh.refreshUntilMs)
        synchronized(lock) {
            if (now().tokens?.access == instead?.access) {
                putIfItCan(if (left == Left.Nothing) otherwise else Connection.MustRenew(otherwise.chosen, loose = true, otherwise.wish))
            }
        }
        return GitHubTrouble.NotKept(left)
    }

    /** The connection has to be made again, if [tokens] are still its own. */
    private fun ended(tokens: Tokens, loose: Boolean): GitHubTrouble.Ended = synchronized(lock) {
        val from = now()
        if (from.tokens?.access == tokens.access) putIfItCan(Connection.MustRenew(from.chosen, loose || from.loose, from.wish))
        GitHubTrouble.Ended()
    }

    /** How the connection stands for this process, and on the disk if that takes it: otherwise the next process asks GitHub with the tokens of before, and learns it anew. */
    private fun putIfItCan(connection: Connection) {
        current.value = connection
        failureOf { file.write(connection) }?.let { Log.w(TAG, "how the connection stands was not stored", it) }
    }

    /** GitHub's sign-in said no, for the reason [why]. */
    private class Refusal(val why: GitHubTrouble) : Exception()

    /** Asks GitHub's sign-in for tokens. It says no with status 200 and an `error`, which is a [Refusal]; any other trouble is no answer of its own. */
    private fun asked(vararg what: Pair<String, String>): Tokens {
        val body = form("client_id" to CLIENT_ID, "client_secret" to secret, *what)
        val sent = Ask("POST", GitHubUrl.web("/login/oauth/access_token"), body = Payload("application/x-www-form-urlencoded", body.encodeToByteArray()))
        val said = http.send(sent).done().json().members()
        said.textOrNull("error")?.let { throw Refusal(refusal(it)) }
        return tokensOf(said)
    }

    private fun refusal(error: String): GitHubTrouble = when (error) {
        "bad_verification_code", "bad_refresh_token" -> GitHubTrouble.Ended()
        "incorrect_client_credentials", "application_suspended", "redirect_uri_mismatch" -> GitHubTrouble.AppRefused()
        "unverified_user_email" -> GitHubTrouble.EmailUnconfirmed()
        else -> GitHubTrouble.Strange("GitHub's sign-in refused in a way it does not document")
    }

    private fun tokensOf(said: JsonObject): Tokens {
        val now = clock.millis()
        fun token(text: String): String = text.takeIf(TOKEN::matches) ?: throw GitHubTrouble.Strange("a token of an unknown shape")
        fun until(name: String): Long? = said.numberOrNull(name)?.let { seconds ->
            if (seconds !in 1..LONGEST_S) throw GitHubTrouble.Strange("a token with no sensible end")
            now + seconds * 1000
        }
        return Tokens(token(said.text("access_token")), until("expires_in"), said.textOrNull("refresh_token")?.let(::token), until("refresh_token_expires_in"))
    }

    private fun Connection.UnderWay.before(): Connection = renews ?: Connection.None

    private fun Connection.UnderWay.takenBack(): Connection = renews?.copy(wish = null) ?: Connection.None

    /** On the disk first: what the app goes by is never ahead of what the next process will find. */
    private fun put(connection: Connection) {
        file.write(connection)
        current.value = connection
    }

    companion object {
        private const val TAG = "GitHubConnection"

        /** The GitHub App `campuslife-backup` (#314). It is no secret: it is in the address the browser shows. */
        private const val CLIENT_ID = "Iv23lis8wXXfaSYvcpC6"

        /** Where the user installs the GitHub App, or changes which repositories it sees. */
        val INSTALL: GitHubUrl = GitHubUrl.web("/apps/campuslife-backup/installations/new")

        /** A token this near its end is renewed before it is used. */
        private const val SOON_MS = 5 * 60 * 1000L
        private const val LONGEST_S = 10L * 365 * 24 * 60 * 60

        /** What may stand in a header. */
        private val TOKEN = Regex("[A-Za-z0-9._-]{1,1024}")

        internal fun jsonOf(body: JsonObject) = Payload("application/json", body.toString().encodeToByteArray())

        internal fun form(vararg what: Pair<String, String>): String =
            what.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, "UTF-8")}" }
    }
}
