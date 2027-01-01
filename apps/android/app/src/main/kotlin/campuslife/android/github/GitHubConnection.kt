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
) {
    /** One change of [current] and the file at a time. */
    private val lock = Any()

    /** One refresh at a time, its request included: GitHub ends both tokens once the refresh token is used. */
    private val refreshing = ReentrantLock()
    private val current = MutableStateFlow<Connection?>(null)

    /** Null until [now] has read it. */
    val state: StateFlow<Connection?> = current.asStateFlow()

    fun now(): Connection = synchronized(lock) { current.value ?: file.read().also { current.value = it } }

    /** Begins an approval and says where the user gives it. One begun before no longer counts. */
    fun begin(): GitHubUrl = synchronized(lock) {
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

    /** The user gives up the approval under way. */
    fun cancel() = synchronized(lock) {
        val from = now()
        if (from is Connection.UnderWay) put(from.before())
    }

    enum class Returned { APPROVED, DECLINED, LATE, NOT_OURS }

    /**
     * Takes what the browser came back with, [address]. Only the answer to the attempt under way counts, and that once: the attempt
     * is gone from the disk before GitHub is asked for the tokens. Throws a [GitHubTrouble] when that fails.
     */
    fun returned(address: String): Returned = synchronized(lock) {
        val from = now()
        val back = ComingBack.of(address)
        if (from !is Connection.UnderWay || back == null || !from.attempt.isOf(back.state)) return Returned.NOT_OURS
        put(from.before())
        if (from.attempt.isLate(clock.millis())) return Returned.LATE
        when (back) {
            is ComingBack.Refused -> if (back.error == "access_denied") Returned.DECLINED else throw refusal(back.error)
            is ComingBack.Approved -> {
                val tokens = asked("code" to back.code, "redirect_uri" to ComingBack.ADDRESS, "code_verifier" to from.attempt.verifier)
                // Another account may have approved this time.
                val failure = failureOf { put(approved(tokens, from.chosen?.copy(account = null))) }
                if (failure != null) throw notKept(tokens, failure, instead = null, otherwise = from.before())
                Returned.APPROVED
            }
        }
    }

    /**
     * Sends what [ask] makes of the user's token, and once more with a new one if GitHub no longer takes it. Throws
     * [GitHubTrouble.Ended] when only the user can go on, and the connection then says so.
     */
    fun send(ask: (token: String) -> Ask): Answer {
        val first = usable()
        val answer = http.send(ask(first.access))
        if (answer.status != 401) return answer
        val second = refreshed(first)
        val again = http.send(ask(second.access))
        if (again.status == 401) throw ended(second, loose = true)
        return again
    }

    /** Whose the present tokens are, asked of GitHub where that is not known. */
    fun account(): String {
        val before = now()
        before.chosen?.account?.let { return it }
        val name = send { Ask("GET", GitHubUrl.api("/user"), it) }.done().json().members().text("login")
        synchronized(lock) {
            val now = now()
            // Not of the tokens that another approval brought meanwhile.
            if (now is Connection.Connected && now.tokens == before.tokens) put(now.copy(chosen = now.chosen.copy(account = name)))
        }
        return name
    }

    /** The chosen repository as it is called now, if it is [repository] still; what is chosen after that. */
    fun renamed(repository: Long, name: String): Chosen? = synchronized(lock) {
        val from = now()
        if (from is Connection.Connected && from.chosen.repository.id == repository && from.chosen.repository.name != name) {
            put(from.copy(chosen = from.chosen.copy(repository = from.chosen.repository.copy(name = name))))
        }
        now().chosen
    }

    /** The user chose [chosen]. */
    fun choose(chosen: Chosen) = synchronized(lock) {
        val tokens = now().tokens ?: throw GitHubTrouble.Ended()
        put(Connection.Connected(tokens, chosen))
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
        val refreshes: Boolean
        val failure: IOException?
        synchronized(lock) {
            from = now()
            // What that gets it can store only under this lock, and so no more.
            refreshes = refreshing.isLocked
            failure = if (from.tokens == null || failureOf { put(between) } == null) null else failureOf { put(Connection.None) }
        }
        val tokens = from.tokens
        val left = when {
            tokens == null -> if (from.ended?.loose == true) Left.Valid(null, null) else Left.Nothing
            revoked(tokens) -> if (refreshes) Left.Valid(null, null) else Left.Nothing
            else -> if (refreshes) Left.Valid(null, null) else Left.Valid(tokens.accessUntilMs, tokens.refreshUntilMs)
        }
        failure?.let { throw it }
        synchronized(lock) { if (now() == between || tokens == null) put(Connection.None) }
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

    private fun usable(): Tokens {
        val tokens = now().tokens ?: throw GitHubTrouble.Ended()
        val over = tokens.accessUntilMs?.let { it - clock.millis() < SOON_MS } ?: false
        return if (over && tokens.refresh != null) refreshed(tokens) else tokens
    }

    /** New tokens in place of [spent], unless another request has got them already. They are on the disk before anybody has them. */
    private fun refreshed(spent: Tokens): Tokens = refreshing.withLock {
        val held = now().tokens ?: throw GitHubTrouble.Ended()
        if (held.access != spent.access) return held
        val refresh = held.refresh ?: throw ended(held, loose = false)
        val fresh = try {
            asked("grant_type" to "refresh_token", "refresh_token" to refresh)
        } catch (_: GitHubTrouble.Ended) {
            throw ended(held, loose = false)
        }
        val failure = failureOf {
            val gone = synchronized(lock) {
                val from = now()
                (from.tokens != held).also { if (!it) put(approved(fresh, from.chosen)) }
            }
            // The user disconnected meanwhile.
            if (gone) {
                revoked(fresh)
                throw GitHubTrouble.Ended()
            }
        }
        if (failure != null) throw notKept(fresh, failure, instead = held, otherwise = Connection.MustRenew(now().chosen, loose = false))
        fresh
    }

    /**
     * Tokens the disk did not take are given up at GitHub too. What is left in place of a connection with the tokens [instead] is
     * [otherwise], or word that GitHub may still take them; one the user ended meanwhile stays ended.
     */
    private fun notKept(fresh: Tokens, failure: IOException, instead: Tokens?, otherwise: Connection): GitHubTrouble.NotKept {
        Log.w(TAG, "the new tokens were not stored", failure)
        val left = if (revoked(fresh)) Left.Nothing else Left.Valid(fresh.accessUntilMs, fresh.refreshUntilMs)
        synchronized(lock) {
            if (now().tokens == instead) over(if (left == Left.Nothing) otherwise else Connection.MustRenew(otherwise.chosen, loose = true))
        }
        return GitHubTrouble.NotKept(left)
    }

    /** The connection has to be made again, if [tokens] are still its own. */
    private fun ended(tokens: Tokens, loose: Boolean): GitHubTrouble.Ended = synchronized(lock) {
        val from = now()
        if (from.tokens?.access == tokens.access) over(Connection.MustRenew(from.chosen, loose))
        GitHubTrouble.Ended()
    }

    /** Ends the connection for this process, and on the disk if that takes it. */
    private fun over(end: Connection) {
        current.value = end
        // The next process finds tokens that GitHub refuses, and comes here again.
        failureOf { file.write(end) }?.let { Log.w(TAG, "that the connection ended was not stored", it) }
    }

    /** Asks GitHub's sign-in for tokens. It says no with status 200 and an `error`. */
    private fun asked(vararg what: Pair<String, String>): Tokens {
        val body = form("client_id" to CLIENT_ID, "client_secret" to secret, *what)
        val sent = Ask("POST", GitHubUrl.web("/login/oauth/access_token"), body = Payload("application/x-www-form-urlencoded", body.encodeToByteArray()))
        val said = http.send(sent).done().json().members()
        said.textOrNull("error")?.let { throw refusal(it) }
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
