package campuslife.android.github

import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Clock
import java.util.Base64
import kotlin.random.Random
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.rules.ExternalResource

/**
 * GitHub as its documentation of 2027-01-02 describes it, in memory: the sign-in, the pages a user presses through and the part
 * of the REST API the app uses. No real GitHub is ever asked. The account, the repositories, their branches and ids are others in
 * every test, so nothing in the app can go by one it knows. A request it does not know, or to a repository other than [chosen]
 * once that is set, fails the test that is under this rule, and so does a write into a repository that it was not asked about right
 * before, as D58 has it.
 */
class FakeGitHub(private val clock: Clock = Clock.systemUTC()) : ExternalResource(), GitHubHttp {
    class Repo(val id: Long, owner: Account, name: String, var branch: String) {
        var owner = owner
            set(value) {
                former += fullName
                field = value
            }
        var name = name
            set(value) {
                former += fullName
                field = value
            }

        /** As it was called before: GitHub sends whoever asks for one of these on to it, until another repository has that name. */
        val former = mutableSetOf<String>()
        var visibility = "private"
        var archived = false
        var disabled = false
        var push = true
        var description: String? = null

        val git = FakeGit { branch }

        /** Files by path; none in an empty repository. */
        val files get() = git.files
        val fullName: String get() = "${owner.login}/$name"
    }

    class Account(val id: Long, val login: String)

    class Installation(val id: Long, val account: Account, val repositories: MutableList<Repo>, var all: Boolean = false, var suspended: Boolean = false)

    /** Each of the two ends by itself when it is revoked; a refresh ends both. */
    private class Grant(val access: String, val refresh: String, var accessUntilMs: Long, var refreshes: Boolean = true)

    private class Code(val challenge: String?)

    /** Who is signed in in the browser, and whose the tokens are that come of an approval there. */
    var user = Account(Random.nextLong(1, 1L shl 40), word("user"))
    val secret = word("secret")
    val installations = mutableListOf<Installation>()

    /** Once set, a request about any other repository fails the test. */
    var chosen: Long? = null

    /** Every request as it came: "GET /user". */
    val asked = mutableListOf<String>()

    /** Every token that came with a request. */
    val tokensSeen = mutableListOf<String>()

    /** Asked before each request: an [Answer] in place of GitHub's, or a [GitHubTrouble] thrown, as if nothing had arrived. */
    var instead: (Ask) -> Answer? = { null }

    /** Asked after each request was done: a [GitHubTrouble] thrown loses the answer. */
    var onTheWayBack: (Ask) -> Unit = {}

    private val outside = mutableListOf<String>()

    /** The writes into a repository that no answer on that repository stood right before. */
    private val unasked = mutableListOf<String>()
    private var answeredOn: Long? = null
    private val codes = mutableMapOf<String, Code>()
    private val grants = mutableListOf<Grant>()

    override fun after() {
        assertEquals("requests GitHub does not know, or about a repository that was not chosen", emptyList<String>(), outside)
        assertEquals("writes without the question whether the repository may be written to", emptyList<String>(), unasked)
    }

    fun repo(name: String = word("repo"), owner: Account = user, vararg files: String): Repo =
        Repo(Random.nextLong(1, 1L shl 40), owner, name, word("branch")).also { repo -> files.forEach { repo.files[it] = "synthetic" } }

    fun account(): Account = Account(Random.nextLong(1, 1L shl 40), word("org"))

    /** The repositories of [user] that the app sees. */
    val own: List<Repo> get() = installations.flatMap { it.repositories }.filter { it.owner.id == user.id }

    // What the user does in the browser.

    /** Signs in on [page] and presses "Authorize": where the browser is sent. */
    fun approve(page: GitHubUrl): String {
        val given = queryOf(page)
        val code = word("code")
        codes[code] = Code(given.getValue("code_challenge"))
        return "$REDIRECT?code=$code&state=${given.getValue("state")}"
    }

    fun decline(page: GitHubUrl): String = "$REDIRECT?error=access_denied&error_description=The+user+has+denied+your+application+access.&state=${queryOf(page).getValue("state")}"

    /** Installs the app to see [repositories]. GitHub asks for an approval of its own then, which knows neither our state nor our challenge. */
    fun install(vararg repositories: Repo, account: Account = user, all: Boolean = false): String {
        val made = Installation(Random.nextLong(1, 1L shl 30), account, repositories.toMutableList(), all)
        installations += made
        val code = word("code")
        codes[code] = Code(null)
        return "$REDIRECT?code=$code&installation_id=${made.id}&setup_action=install"
    }

    /** What is asked of the user on the page the app opens for an approval, as the documentation has it. */
    private fun queryOf(page: GitHubUrl): Map<String, String> {
        check(page.text.startsWith("https://github.com/login/oauth/authorize?")) { "no page for an approval: $page" }
        val given = formOf(URI(page.text).rawQuery)
        check(given["client_id"] == CLIENT_ID && given["redirect_uri"] == REDIRECT) { "GitHub does not know this app: $given" }
        check(given["code_challenge_method"] == "S256" && given["code_challenge"].orEmpty().length == 43) { "no PKCE: $given" }
        return given
    }

    // What the app asks.

    /** Ends every access token, as after 8 hours. */
    fun expire() = grants.forEach { it.accessUntilMs = 0 }

    /** Ends every approval, as the user can on GitHub. */
    fun revokeAll() = grants.clear()

    fun works(token: String): Boolean = grants.any { (it.access == token && it.accessUntilMs > clock.millis()) || (it.refresh == token && it.refreshes) }

    /** Of how many approvals GitHub still takes one token or the other. */
    val valid: Int get() = grants.count { works(it.access) || works(it.refresh) }

    @Synchronized
    override fun send(ask: Ask): Answer {
        val uri = URI(ask.url.text)
        asked += "${ask.method} ${uri.rawPath}"
        ask.token?.let { tokensSeen += it }
        val into = INTO.matchEntire(uri.path)?.groupValues?.get(1)?.toLong()
        if (ask.method != "GET" && into != null && into != answeredOn) unasked += asked.last()
        val about = ABOUT.matchEntire(uri.path)?.groupValues?.get(1)?.toLong()
        val before = answeredOn
        answeredOn = null
        instead(ask)?.let { return it }
        val body = ask.body?.let { payload -> payload.open().use { it.readBytes() }.also { assertEquals(payload.length, it.size.toLong()) } }?.decodeToString()
        val answer = if (uri.host == "github.com") signIn(ask, uri, body) else api(ask, uri, body)
        onTheWayBack(ask)
        if (ask.take != null && answer.status == 200) {
            val left = answer.body.inputStream()
            try {
                ask.take.invoke(left)
            } finally {
                chosenGit(uri)?.archiveRead = answer.body.size.toLong() - left.available()
            }
            return Answer(200, emptyMap(), ByteArray(0))
        }
        // A request that was refused for its token, and the sign-in for another, come between the two at most.
        answeredOn = if (answer.status == 401 || uri.host == "github.com") before else about.takeIf { answer.status == 200 }
        return answer
    }

    private fun signIn(ask: Ask, uri: URI, body: String?): Answer {
        if (ask.method != "POST" || uri.path != "/login/oauth/access_token" || body == null) return unknown(ask)
        val given = formOf(body)
        if (given["client_id"] != CLIENT_ID || given["client_secret"] != secret) return error("incorrect_client_credentials")
        if (given["grant_type"] == "refresh_token") {
            val spent = grants.firstOrNull { it.refresh == given["refresh_token"] && it.refreshes } ?: return error("bad_refresh_token")
            grants -= spent
            return granted()
        }
        // A code is good once, whoever brings it.
        val code = codes.remove(given["code"]) ?: return error("bad_verification_code")
        if (code.challenge != given["code_verifier"]?.let(::challengeOf)) return error("bad_verification_code")
        if (given["redirect_uri"] != REDIRECT) return error("redirect_uri_mismatch")
        return granted()
    }

    private fun granted(): Answer {
        val grant = Grant("ghu_${letters(36)}", "ghr_${letters(76)}", clock.millis() + 28_800_000).also(grants::add)
        return answer(200, buildJsonObject {
            put("access_token", grant.access)
            put("expires_in", 28_800)
            put("refresh_token", grant.refresh)
            put("refresh_token_expires_in", 15_897_600)
            put("scope", "")
            put("token_type", "bearer")
        })
    }

    private fun api(ask: Ask, uri: URI, body: String?): Answer {
        if (ask.method == "POST" && uri.path == "/credentials/revoke") {
            if (ask.token != null) return answer(403, message("Must not be authenticated"))
            val ended = json(body).getValue("credentials").jsonArray.map { it.jsonPrimitive.content }
            grants.filter { it.access in ended }.forEach { it.accessUntilMs = 0 }
            grants.filter { it.refresh in ended }.forEach { it.refreshes = false }
            return answer(202, JsonObject(emptyMap()))
        }
        if (grants.none { it.access == ask.token && it.accessUntilMs > clock.millis() }) return answer(401, message("Bad credentials"))
        val path = uri.path.trimEnd('/').split("/").drop(1)
        return when {
            ask.method == "POST" && path == listOf("user", "repos") -> make(json(body))
            path[0] == "repositories" && path.size > 2 && (path[2] == "git" || ask.method != "GET") -> git(ask, path[1].toLong(), path.drop(2), body)
            ask.method != "GET" -> unknown(ask)
            path == listOf("user") -> answer(200, accountJson(user))
            path == listOf("user", "installations") -> paged(uri, "installations", installations.map(::installationJson))
            path.size == 4 && path.take(2) == listOf("user", "installations") && path[3] == "repositories" ->
                installations.firstOrNull { it.id.toString() == path[2] }?.let { found -> paged(uri, "repositories", found.repositories.map(::repoJson)) } ?: missing()
            path.size == 3 && path[0] == "repos" ->
                called("${path[1]}/${path[2]}")?.let { repository(ask, it.id, emptyList()) } ?: missing()
            path[0] == "repositories" && path.size >= 2 -> repository(ask, path[1].toLong(), path.drop(2))
            else -> unknown(ask)
        }
    }

    private fun called(name: String): Repo? = installations.filter { !it.suspended }.flatMap { it.repositories }
        .run { firstOrNull { it.fullName.equals(name, ignoreCase = true) } ?: firstOrNull { name in it.former } }

    private fun repository(ask: Ask, id: Long, rest: List<String>): Answer {
        if (chosen != null && id != chosen) return unknown(ask)
        val repo = seen(id) ?: return missing()
        val uri = URI(ask.url.text)
        return when {
            rest.isEmpty() -> answer(200, repoJson(repo))
            uri.rawQuery != null || rest[0] == "zipball" -> repo.git.answer(rest, formOf(uri.rawQuery.orEmpty())) ?: unknown(ask)
            rest[0] == "contents" -> contents(repo, rest.drop(1).joinToString("/"))
            else -> unknown(ask)
        }
    }

    private fun git(ask: Ask, id: Long, rest: List<String>, body: String?): Answer {
        if (chosen != null && id != chosen) return unknown(ask)
        val repo = seen(id) ?: return missing()
        if (ask.method != "GET" && !repo.push) return answer(403, message("Resource not accessible by integration"))
        val query = URI(ask.url.text).rawQuery
        return repo.git.answer(ask.method, if (query == null) rest else rest.dropLast(1) + "${rest.last()}?$query", body?.let(::json)) ?: unknown(ask)
    }

    private fun chosenGit(uri: URI) = uri.path.split('/').getOrNull(2)?.toLongOrNull()?.let(::seen)?.git

    private fun seen(id: Long): Repo? = installations.filter { !it.suspended }.flatMap { it.repositories }.firstOrNull { it.id == id }

    private fun contents(repo: Repo, folder: String): Answer {
        if (repo.files.isEmpty()) return answer(404, message("This repository is empty."))
        val within = if (folder.isEmpty()) "" else "$folder/"
        val inside = repo.files.keys.filter { it.startsWith(within) }.map { it.removePrefix(within) }
        if (inside.isEmpty()) return missing()
        return answer(200, buildJsonArray {
            for (name in inside.map { it.substringBefore("/") }.distinct()) {
                add(buildJsonObject {
                    put("name", name)
                    put("type", if (inside.contains(name)) "file" else "dir")
                })
            }
        })
    }

    private fun make(asked: JsonObject): Answer {
        val name = asked.getValue("name").jsonPrimitive.content
        val own = installations.firstOrNull { it.account.id == user.id } ?: return answer(403, message("Resource not accessible by integration"))
        if (own.repositories.any { it.owner.id == user.id && it.name.equals(name, ignoreCase = true) } || name in taken) {
            return answer(422, buildJsonObject {
                put("message", "Repository creation failed.")
                putJsonArray("errors") {
                    add(buildJsonObject {
                        put("resource", "Repository")
                        put("code", "custom")
                        put("field", "name")
                        put("message", "name already exists on this account")
                    })
                }
            })
        }
        val made = repo(name).apply {
            visibility = if (asked["private"] == JsonPrimitive(true)) "private" else "public"
            description = asked["description"]?.jsonPrimitive?.content
            if (asked["auto_init"] == JsonPrimitive(true)) files["README.md"] = "# $name"
        }
        own.repositories += made
        return answer(201, repoJson(made))
    }

    /** Names of repositories of the account that the app does not see. */
    val taken = mutableSetOf<String>()

    private fun paged(uri: URI, name: String, all: List<JsonObject>): Answer {
        val asked = formOf(uri.rawQuery.orEmpty())
        val size = (asked["per_page"] ?: "30").toInt().coerceAtMost(100)
        val page = (asked["page"] ?: "1").toInt()
        return answer(200, buildJsonObject {
            put("total_count", all.size)
            put(name, JsonArray(all.drop((page - 1) * size).take(size)))
        })
    }

    private fun installationJson(installation: Installation) = buildJsonObject {
        put("id", installation.id)
        put("account", accountJson(installation.account))
        put("repository_selection", if (installation.all) "all" else "selected")
        put("html_url", "https://github.com/settings/installations/${installation.id}")
        put("suspended_at", if (installation.suspended) "2027-01-01T00:00:00Z" else null)
    }

    private fun missing() = answer(404, message("Not Found"))

    private fun unknown(ask: Ask): Answer = missing().also { outside += "${ask.method} ${ask.url}" }

    private fun error(name: String) = answer(200, buildJsonObject {
        put("error", name)
        put("error_description", "synthetic")
    })

    companion object {
        private const val CLIENT_ID = "Iv23lis8wXXfaSYvcpC6"
        private const val REDIRECT = "campuslife://github"
        private val ABOUT = Regex("/repositories/([0-9]+)/?")
        private val INTO = Regex("/repositories/([0-9]+)/.+")

        fun answer(status: Int, body: JsonElement, vararg headers: Pair<String, String>) = Answer(status, mapOf(*headers), body.toString().encodeToByteArray())

        fun repoJson(repo: Repo) = buildJsonObject {
            put("id", repo.id)
            put("name", repo.name)
            put("full_name", repo.fullName)
            put("owner", accountJson(repo.owner))
            put("description", repo.description)
            put("private", repo.visibility != "public")
            put("visibility", repo.visibility)
            put("archived", repo.archived)
            put("disabled", repo.disabled)
            put("default_branch", repo.branch)
            putJsonObject("permissions") {
                put("pull", true)
                put("push", repo.push)
            }
        }

        private fun accountJson(account: Account) = buildJsonObject {
            put("login", account.login)
            put("id", account.id)
            put("html_url", "https://github.com/${account.login}")
        }

        fun message(text: String): JsonObject = buildJsonObject { put("message", text) }

        fun word(of: String): String = "$of-${letters(8)}"

        private fun letters(count: Int): String = (1..count).map { ('a'..'z').random() }.joinToString("")

        fun challengeOf(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))

        private fun formOf(query: String): Map<String, String> = query.split("&").filter { it.isNotEmpty() }
            .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("=", ""), "UTF-8") }

        private fun json(body: String?) = kotlinx.serialization.json.Json.parseToJsonElement(body.orEmpty()) as JsonObject
    }
}
