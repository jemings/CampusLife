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

    /** GitHub did not say of it what has to be known. */
    UNSAID,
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
    /** GitHub refused the repositories of one place where the app is installed, as an organisation may ask for a sign-in of its own. */
    val unread: Boolean,
) {
    /** Whether the account's own repository of that [name] is listed. */
    fun lists(name: String): Boolean = repositories.any { it.name.equals("$account/$name", ignoreCase = true) }
}

/** The repositories the user lets the app see: choosing one, making one, and whether the chosen one may be written to. */
class Repositories(private val connection: GitHubConnection) {
    /** Everything the account shows the app now. */
    fun reach(): Reach {
        val user = get("/user").json().members()
        val userId = user.number("id")
        val installations = pages("/user/installations", "installations").filter { it.textOrNull("suspended_at") == null }
        val lists = installations.map { repositoriesOf(it.number("id")) }
        return Reach(
            account = user.text("login"),
            repositories = lists.filterNotNull().flatten().map(::foundOf).distinctBy { it.id }.sortedBy { it.name.lowercase() },
            installed = installations.isNotEmpty(),
            makes = installations.any { (it["account"] as? JsonObject)?.numberOrNull("id") == userId },
            narrow = installations.firstOrNull { it.text("repository_selection") != "selected" }
                ?.let { it.textOrNull("html_url")?.let(GitHubUrl::of) ?: GitHubConnection.INSTALL },
            more = installations.size >= MOST || lists.any { it != null && it.size >= MOST },
            unread = null in lists,
        )
    }

    /** Null when GitHub refuses them for this installation alone. */
    private fun repositoriesOf(installation: Long): List<JsonObject>? = try {
        pages("/user/installations/$installation/repositories", "repositories")
    } catch (_: GitHubTrouble.Forbidden) {
        null
    } catch (_: GitHubTrouble.Missing) {
        null
    }

    /** Whether [account] has a repository of that [name] which the app sees, also one that no list shows yet. */
    fun isThere(account: String, name: String): Boolean = try {
        get("/repos/$account/$name")
        true
    } catch (_: GitHubTrouble.Missing) {
        false
    }

    /** Whether the chosen repository may be written to. */
    sealed interface Standing {
        data class Fit(val chosen: Chosen) : Standing

        /** [found] is the repository as it is now, if it is there. */
        data class Refused(val why: Unfit, val found: Found?) : Standing
    }

    /**
     * Asks GitHub whether the chosen repository may be written to, now. **Ask before every upload, and go on only with
     * [Standing.Fit]** (D56): a repository is made public, or given away, at any time and by anybody who may. Throws
     * [GitHubTrouble] when GitHub does not say, which is no yes either.
     */
    fun standing(): Standing {
        val chosen = connection.now().chosen ?: throw GitHubTrouble.Ended()
        val found = look(chosen.repository.id) ?: return Standing.Refused(Unfit.GONE, null)
        if (found.ownerId != chosen.repository.ownerId) return Standing.Refused(Unfit.TRANSFERRED, found)
        found.unfit?.let { return Standing.Refused(it, found) }
        val now = connection.renamed(found.id, found.name) ?: throw GitHubTrouble.Ended()
        // The user chose another one while GitHub was asked: this answer is not about that.
        return if (now.repository.id == found.id) Standing.Fit(now) else standing()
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
        val top = entries("/repositories/$id/contents/")
        if (Entry(FOLDER, "dir") in top && Entry(MANIFEST, "file") in entries("/repositories/$id/contents/$FOLDER")) return Holds.BACKUP
        val isNew = top.all { it.type == "file" && (it.name.lowercase().substringBefore(".") in OF_A_NEW_ONE || it.name in GIT_OWN) }
        return if (isNew) Holds.NOTHING else Holds.OTHER
    }

    private data class Entry(val name: String, val type: String)

    /** What is in a folder, and nothing where there is no folder: an empty repository has not even the first one. */
    private fun entries(path: String): List<Entry> = try {
        val listed = get(path).json() as? JsonArray ?: throw GitHubTrouble.Strange("no list of what is in a folder")
        listed.map { it.members() }.map { Entry(it.text("name"), it.text("type")) }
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

    /**
     * Fit is only what GitHub says is private, neither archived nor disabled, and writable for the user: what it leaves out is no
     * yes. `visibility` alone may be missing, as its schema does not promise it (D56).
     */
    private fun foundOf(said: JsonObject): Found {
        val private = said.flagOrNull("private")
        val archived = said.flagOrNull("archived")
        val disabled = said.flagOrNull("disabled")
        val push = (said["permissions"] as? JsonObject)?.flagOrNull("push")
        val visibility = said["visibility"]?.let { said.textOrNull("visibility").orEmpty() }
        val unfit = when {
            private == false || visibility == "public" -> Unfit.PUBLIC
            visibility == "internal" -> Unfit.INTERNAL
            archived == true -> Unfit.ARCHIVED
            disabled == true -> Unfit.DISABLED
            push == false -> Unfit.READ_ONLY
            private == null || archived == null || disabled == null || push == null || visibility != null && visibility != "private" -> Unfit.UNSAID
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
