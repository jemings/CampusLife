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

/** A repository as GitHub describes it now, and why it is [unfit], if it is. [branch] is its default one, if GitHub told. */
data class Found(val id: Long, val ownerId: Long, val name: String, val unfit: Unfit?, val branch: String? = null)

/** An account of GitHub's: its [id] stays, its [login] is how it is called now. */
data class Account(val id: Long, val login: String)

/** What the account shows the app: its repositories and where the app is installed. */
data class Reach(
    val account: Account,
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
    fun lists(name: String): Boolean = repositories.any { it.name.equals("${account.login}/$name", ignoreCase = true) }

    /** The first name from [name] on that no repository of the account has in the list. */
    fun free(name: String): String = generateSequence(name, Repositories::nextName).first { !lists(it) }
}

/** The repositories the user lets the app see: choosing one, making one, and whether the chosen one may be written to. */
class Repositories(private val approval: Approval) {
    /** Everything the account shows the app now. */
    fun reach(): Reach {
        val account = get("/user").json().members().let { Account(it.number("id"), it.text("login")) }
        val installations = pages("/user/installations", "installations").filter { it.textOrNull("suspended_at") == null }
        val lists = installations.map { repositoriesOf(it.number("id")) }
        return Reach(
            account = account,
            repositories = lists.filterNotNull().flatten().map(::foundOf).distinctBy { it.id }.sortedBy { it.name.lowercase() },
            installed = installations.isNotEmpty(),
            makes = installations.any { (it["account"] as? JsonObject)?.numberOrNull("id") == account.id },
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

    /** Whether the repository [chosen] may be written to. */
    sealed interface Standing {
        val chosen: Chosen

        /** [branch] is its default one now. */
        data class Fit(override val chosen: Chosen, val branch: String) : Standing

        /** [found] is the repository as it is now, if it is there. */
        data class Refused(override val chosen: Chosen, val why: Unfit, val found: Found?) : Standing
    }

    /**
     * Asks GitHub whether the chosen repository may be written to, now. **Ask before every upload, and go on only with
     * [Standing.Fit]** (D56): a repository is made public, or given away, at any time and by anybody who may. Throws
     * [GitHubTrouble] when GitHub does not say, which is no yes either.
     */
    fun standing(): Standing {
        val chosen = approval.now().chosen ?: throw GitHubTrouble.Ended()
        val found = look(chosen.repository.id)?.found ?: return Standing.Refused(chosen, Unfit.GONE, null)
        if (found.ownerId != chosen.repository.ownerId) return Standing.Refused(chosen, Unfit.TRANSFERRED, found)
        found.unfit?.let { return Standing.Refused(chosen, it, found) }
        val now = approval.renamed(found.id, found.name) ?: throw GitHubTrouble.Ended()
        // The user chose another one while GitHub was asked: this answer is not about that.
        return if (now.repository.id == found.id) Standing.Fit(now, found.branch ?: throw GitHubTrouble.Strange("a repository without a default branch")) else standing()
    }

    sealed interface Choice {
        /** It is the one now. [backup] is that a backup is in it already. */
        data class Made(val chosen: Chosen, val backup: Boolean) : Choice

        /** Other things are in it. Nothing is chosen until the user says that it shall be this one all the same. */
        data class HoldsOther(val found: Found) : Choice

        data class Refused(val id: Long, val name: String?, val why: Unfit) : Choice
    }

    /**
     * Chooses the repository [id] for the account of that name, if GitHub still describes it as fit. One that was asked for before is
     * waited for no more, whatever GitHub says: this is the user's last word.
     */
    fun choose(account: String, id: Long, evenSo: Boolean = false): Choice {
        val wish = approval.now().wish?.also(approval::settled)
        val described = look(id) ?: return Choice.Refused(id, null, Unfit.GONE)
        val found = described.found
        found.unfit?.let { return Choice.Refused(id, found.name, it) }
        val holds = holds(id)
        if (holds == Holds.OTHER && !evenSo) return Choice.HoldsOther(found)
        val made = approval.now().chosen?.repository?.takeIf { it.id == id }?.made ?: wish?.let(described::isOf) ?: false
        return take(account, found, made, backup = holds == Holds.BACKUP)
    }

    private fun take(account: String, found: Found, made: Boolean, backup: Boolean): Choice {
        val chosen = Chosen(account, Repository(found.id, found.ownerId, found.name, made))
        approval.choose(chosen)
        return Choice.Made(chosen, backup)
    }

    /** What became of a [Wish] for a new repository. */
    sealed interface Wished {
        /** The app made it, and [choice] is what came of choosing it. [late] is that it was asked for before, and GitHub's answer on that was lost. */
        data class Ours(val choice: Choice, val late: Boolean) : Wished

        /** Another repository of the account has that [name], and the one wished for was not made. */
        data class Taken(val name: String) : Wished

        /** There is one of that [name], which GitHub does not show the app: it can be the one wished for, or another. */
        data class Hidden(val name: String) : Wished

        /** GitHub takes no such [name]. */
        data class NoName(val name: String) : Wished

        /** GitHub does not say whether the one of that [name] was made. */
        data class Unknown(val name: String) : Wished
    }

    /**
     * Makes a private repository of that [name] for [account] and chooses it. It goes by a mark of its own, written down before
     * GitHub is asked and kept there in the repository's description (D56), so a lost answer leaves no second one behind: whether the
     * one asked for before is there is settled first. Throws a [GitHubTrouble] when nothing was made.
     */
    fun make(account: Account, name: String): Wished {
        val open = openWish(account)
        val became = open?.let { becameOrUnknown(account, it) }
        if (became != null && (became !is Wished.Taken || became.name.equals(name, ignoreCase = true))) return became
        // What was sent before may still arrive, and under the same mark it is known then too.
        val again = open?.takeIf { became == null && it.name.equals(name, ignoreCase = true) }
        val wish = again ?: Wish.made(account.id, name).also(approval::wish)
        val failure = try {
            return Wished.Ours(ours(account, sent(wish)), late = false)
        } catch (failure: GitHubTrouble) {
            failure
        }
        val exists = failure is GitHubTrouble.Invalid && failure.exists
        if (failure.mayBeDone || exists && again != null) {
            val found = becameOrUnknown(account, wish) ?: if (exists) Wished.Hidden(wish.name) else throw failure
            return if (found is Wished.Ours) found.copy(late = false) else found
        }
        if (again == null) approval.settled(wish)
        return when {
            exists -> Wished.Taken(name)
            failure is GitHubTrouble.Invalid && failure.field == "name" -> Wished.NoName(name)
            else -> throw failure
        }
    }

    /**
     * What became of the repository that [account] asked for and had no answer on, which is chosen if it is there. Null where GitHub
     * has none of that name, or none was asked for.
     */
    fun settle(account: Account): Wished? = openWish(account)?.let { became(account, it) }

    private fun openWish(account: Account): Wish? = approval.now().wish?.takeIf { it.account == account.id }

    /** Asks for the repository of [wish] by its name, as a list can lag behind. */
    private fun became(account: Account, wish: Wish): Wished? {
        val there = try {
            describedIn(get("/repos/${account.login}/${wish.name}"))
        } catch (_: GitHubTrouble.Missing) {
            return null
        }
        if (there.isOf(wish)) return Wished.Ours(ours(account, there), late = true)
        approval.settled(wish)
        return Wished.Taken(wish.name)
    }

    /** As [became]; where GitHub does not say, that is what is known, unless the approval has ended. */
    private fun becameOrUnknown(account: Account, wish: Wish): Wished? = try {
        became(account, wish)
    } catch (silent: GitHubTrouble) {
        if (approval.now().tokens == null) throw silent
        Wished.Unknown(wish.name)
    }

    private fun sent(wish: Wish): Described {
        val asked = buildJsonObject {
            put("name", wish.name)
            put("description", "$MADE_FOR ${wish.mark}")
            put("private", true)
            // A first commit: no branch can be made in an empty repository.
            put("auto_init", true)
        }
        return describedIn(approval.send { Ask("POST", GitHubUrl.api("/user/repos"), it, GitHubConnection.jsonOf(asked)) }.done())
    }

    /** Chooses [made], which the app made. */
    private fun ours(account: Account, made: Described): Choice {
        val unfit = made.found.unfit ?: return take(account.login, made.found, made = true, backup = false)
        approval.now().wish?.let(approval::settled)
        return Choice.Refused(made.found.id, made.found.name, unfit)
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

    /** A repository, and what is written beside it for people. */
    private class Described(val found: Found, private val description: String) {
        /** Whether this is the one that came of [wish]. The user can write more beside it, and give it away. */
        fun isOf(wish: Wish): Boolean = wish.mark in description && found.ownerId == wish.account
    }

    private fun describedIn(answer: Answer): Described = answer.json().members().let { Described(foundOf(it), it.textOrNull("description").orEmpty()) }

    private fun look(id: Long): Described? = try {
        describedIn(get("/repositories/$id")).also {
            if (it.found.id != id) throw GitHubTrouble.Strange("another repository than the one asked for")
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
        return Found(said.number("id"), owner.number("id"), said.text("full_name"), unfit, said.textOrNull("default_branch"))
    }

    private fun get(path: String): Answer = approval.send { Ask("GET", GitHubUrl.api(path), it) }.done()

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

        /** What stands beside a repository the app made, before its mark: GitHub shows it to the user. */
        private const val MADE_FOR = "CampusLife 앱이 백업을 두려고 만든 저장소입니다. 앱이 알아보는 표시:"

        /** The name to offer after [name]: `notes`, `notes-2`, `notes-3`. */
        internal fun nextName(name: String): String =
            COUNTED.matchEntire(name)?.destructured?.let { (stem, count) -> "$stem-${count.toInt() + 1}" } ?: "$name-2"

        private val COUNTED = Regex("(.*)-([2-9]|[1-9][0-9]{1,3})")
    }
}
