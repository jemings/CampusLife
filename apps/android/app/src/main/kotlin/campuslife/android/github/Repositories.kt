package campuslife.android.github

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Why nothing is backed up to a repository. */
enum class Unfit {
    /** Anybody can read it. */
    PUBLIC,

    /** Everybody of the company or school that owns it can read it. */
    INTERNAL,
    ARCHIVED,
    DISABLED,
    READ_ONLY,

    /** It is not there, or the app no longer sees it: GitHub answers both alike. */
    GONE,

    /** It belongs to another account than when it was chosen. */
    TRANSFERRED,
}

/** A repository as GitHub describes it now, and why it is [unfit], if it is. */
data class Found(val id: Long, val ownerId: Long, val name: String, val unfit: Unfit?)

/** What the account shows the app: its repositories and where the app is installed. */
data class Reach(
    val account: String,
    val repositories: List<Found>,
    /** Whether the app is installed anywhere, so that it can see any repository at all. */
    val installed: Boolean,
    /** Whether it may make a repository in the user's own account. */
    val makes: Boolean,
    /** The page that narrows an installation which sees all repositories, also those made later; null when there is none such. */
    val narrow: GitHubUrl?,
    /** There are more than are listed. */
    val more: Boolean,
)

/** The repositories the user lets the app see: choosing one, making one, and whether the chosen one may be written to. */
class Repositories(private val connection: GitHubConnection) {
    /** Everything the account shows the app now. */
    fun reach(): Reach {
        val user = get("/user").json().members()
        val userId = user.number("id")
        val installations = pages("/user/installations", "installations").filter { it.textOrNull("suspended_at") == null }
        val lists = installations.map { pages("/user/installations/${it.number("id")}/repositories", "repositories") }
        return Reach(
            account = user.text("login"),
            repositories = lists.flatten().map(::foundOf).distinctBy { it.id }.sortedBy { it.name.lowercase() },
            installed = installations.isNotEmpty(),
            makes = installations.any { (it["account"] as? JsonObject)?.numberOrNull("id") == userId },
            narrow = installations.firstOrNull { it.textOrNull("repository_selection") != "selected" }
                ?.let { it.textOrNull("html_url")?.let(GitHubUrl::of) ?: GitHubConnection.INSTALL },
            more = installations.size >= MOST || lists.any { it.size >= MOST },
        )
    }

    /** Whether the chosen repository may be written to. */
    sealed interface Standing {
        data class Fit(val chosen: Chosen) : Standing

        data class Refused(val why: Unfit) : Standing
    }

    /**
     * Asks GitHub whether the chosen repository may be written to, now. **Ask before every upload, and go on only with
     * [Standing.Fit]** (D56): a repository is made public, or given away, at any time and by anybody who may. Throws
     * [GitHubTrouble] when GitHub does not say, which is no yes either.
     */
    fun standing(): Standing {
        val chosen = connection.now().chosen ?: throw GitHubTrouble.Ended()
        val found = look(chosen.repository.id) ?: return Standing.Refused(Unfit.GONE)
        if (found.ownerId != chosen.repository.ownerId) return Standing.Refused(Unfit.TRANSFERRED)
        found.unfit?.let { return Standing.Refused(it) }
        if (found.name == chosen.repository.name) return Standing.Fit(chosen)
        return Standing.Fit(chosen.copy(repository = chosen.repository.copy(name = found.name)).also(connection::choose))
    }

    /** After the user approved once more: the account may be another than the one that chose the repository. */
    fun recheckAccount() {
        val chosen = connection.now().chosen ?: return
        val account = get("/user").json().members().text("login")
        if (account != chosen.account) connection.choose(chosen.copy(account = account))
    }

    sealed interface Choice {
        /** It is the one now. [backup] is that a backup is in it already. */
        data class Made(val chosen: Chosen, val backup: Boolean) : Choice

        /** Other things are in it. Nothing is chosen until the user says that it shall be this one all the same. */
        data class HoldsOther(val found: Found) : Choice

        data class Refused(val name: String?, val why: Unfit) : Choice
    }

    /** Chooses the repository [id] for [account], if GitHub still describes it as fit. */
    fun choose(account: String, id: Long, evenSo: Boolean = false): Choice {
        val found = look(id) ?: return Choice.Refused(null, Unfit.GONE)
        found.unfit?.let { return Choice.Refused(found.name, it) }
        val holds = holds(id)
        if (holds == Holds.OTHER && !evenSo) return Choice.HoldsOther(found)
        val before = connection.now().chosen?.repository?.takeIf { it.id == id }
        return take(account, found, made = before?.made ?: false, backup = holds == Holds.BACKUP)
    }

    /**
     * Makes a private repository of that [name] in the user's own account and chooses it. Throws [GitHubTrouble.Invalid] when
     * GitHub does not take the name; after any other trouble the repository may be there.
     */
    fun make(account: String, name: String): Choice {
        val asked = buildJsonObject {
            put("name", name)
            put("private", true)
            // A first commit: no branch can be made in an empty repository.
            put("auto_init", true)
        }
        val found = foundOf(connection.send { Ask("POST", GitHubUrl.api("/user/repos"), it, GitHubConnection.jsonOf(asked)) }.done().json().members())
        found.unfit?.let { return Choice.Refused(found.name, it) }
        return take(account, found, made = true, backup = false)
    }

    private fun take(account: String, found: Found, made: Boolean, backup: Boolean): Choice {
        val chosen = Chosen(account, Repository(found.id, found.ownerId, found.name, made))
        connection.choose(chosen)
        return Choice.Made(chosen, backup)
    }

    private enum class Holds { NOTHING, OTHER, BACKUP }

    /** What is in the repository, by the names at its top and in the app's own folder; nothing in it is read. */
    private fun holds(id: Long): Holds {
        val top = names("/repositories/$id/contents/")
        if (FOLDER in top && MANIFEST in names("/repositories/$id/contents/$FOLDER")) return Holds.BACKUP
        return if (top.all { it.lowercase().substringBefore(".") in OF_A_NEW_ONE || it in GIT_OWN }) Holds.NOTHING else Holds.OTHER
    }

    /** The names in a folder, and none where there is no folder: an empty repository has not even the first one. */
    private fun names(path: String): List<String> = try {
        (get(path).json() as? JsonArray).orEmpty().map { it.members().text("name") }
    } catch (_: GitHubTrouble.Missing) {
        emptyList()
    }

    private fun look(id: Long): Found? = try {
        foundOf(get("/repositories/$id").json().members()).also {
            if (it.id != id) throw GitHubTrouble.Strange("another repository than the one asked for")
        }
    } catch (_: GitHubTrouble.Missing) {
        null
    }

    /** Private is only what GitHub says is private: a word this app does not know is taken for the widest. */
    private fun foundOf(said: JsonObject): Found {
        val visibility = said.textOrNull("visibility")
        val unfit = when {
            !said.flag("private") || visibility == "public" -> Unfit.PUBLIC
            visibility != null && visibility != "private" -> Unfit.INTERNAL
            said.flagOrNull("archived") == true -> Unfit.ARCHIVED
            said.flagOrNull("disabled") == true -> Unfit.DISABLED
            (said["permissions"] as? JsonObject)?.flagOrNull("push") == false -> Unfit.READ_ONLY
            else -> null
        }
        val owner = said["owner"]?.members() ?: throw GitHubTrouble.Strange("a repository without an owner")
        return Found(said.number("id"), owner.number("id"), said.text("full_name"), unfit)
    }

    private fun get(path: String): Answer = connection.send { Ask("GET", GitHubUrl.api(path), it) }.done()

    /** Every entry of a list GitHub gives in pages, up to [MOST]. */
    private fun pages(path: String, name: String): List<JsonObject> {
        val all = mutableListOf<JsonObject>()
        for (page in 1..MOST / PAGE) {
            val said = get("$path?per_page=$PAGE&page=$page").json().members().list(name)
            all += said
            if (said.size < PAGE) break
        }
        return all
    }

    companion object {
        /** The one folder of a repository the app writes to, and the file that says a backup is there (D54). */
        const val FOLDER = "campuslife"
        private const val MANIFEST = "backup.json"
        private const val PAGE = 100
        private const val MOST = 1000
        private val OF_A_NEW_ONE = setOf("readme", "license", "licence")
        private val GIT_OWN = setOf(".gitignore", ".gitattributes")

        /** What GitHub takes as a repository's name as it is typed. */
        fun isName(text: String): Boolean = NAME.matches(text) && text != "." && text != ".." && !text.endsWith(".git", ignoreCase = true)

        private val NAME = Regex("[A-Za-z0-9._-]{1,100}")
    }
}
