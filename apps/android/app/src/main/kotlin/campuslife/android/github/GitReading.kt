package campuslife.android.github

import campuslife.owner.GitEntry
import campuslife.owner.blobSha
import java.io.InputStream
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** The commits, folders and files of one [repository], and its [branch], as GitHub gives them. Everything throws [GitHubTrouble]. */
open class GitReading(private val approval: Approval, repository: Long, private val branch: String) {
    protected val at = "/repositories/$repository"
    protected val ref = "heads/${GitHubUrl.inPath(branch)}"

    /** A folder of a commit: its [entries] by name, and the [sizes] of the files among them in bytes. */
    class Folder(val entries: Map<String, GitEntry>, val sizes: Map<String, Long>)

    /** The commit the branch is at; null in a repository without commits, which has no branch either. */
    fun head(): String? {
        val answer = get("$at/git/ref/$ref")
        // An empty repository answers as one that is being changed does.
        if (answer.status == CONFLICT || answer.status == NOT_THERE) return null
        return sha(answer.done().json().members()["object"]?.members() ?: throw GitHubTrouble.Strange("a branch without a commit"))
    }

    /** The sha of the top folder of [commit]. */
    fun treeOf(commit: String): String = sha(get("$at/git/commits/$commit").done().json().members()["tree"]?.members() ?: throw GitHubTrouble.Strange("a commit without a tree"))

    /** What is in the folder [sha] itself. */
    fun folder(sha: String): Folder {
        val said = get("$at/git/trees/$sha").done().json().members()
        // A list that leaves some out would have the rest taken for gone.
        if (said.flag("truncated")) throw GitHubTrouble.Strange("a folder that is not listed whole")
        val listed = said.list("tree")
        return Folder(
            listed.associate { it.text("path") to GitEntry(it.text("mode").trimStart('0'), sha(it)) },
            listed.mapNotNull { entry -> entry.numberOrNull("size")?.let { entry.text("path") to it } }.toMap(),
        )
    }

    fun file(sha: String): ByteArray {
        val said = get("$at/git/blobs/$sha").done().json().members()
        if (said.text("encoding") != "base64") throw GitHubTrouble.Strange("a file that is no base64")
        return decoded(said.text("content"), sha)
    }

    /** A file of a commit: the [sha] of its bytes and how many GitHub says they are. */
    data class Listed(val sha: String, val size: Long)

    /** Every file under the folder of this tree, by its path; null where GitHub does not list them all at once. */
    fun everyFile(tree: String): Map<String, Listed>? {
        val said = get("$at/git/trees/$tree?recursive=1").done().json().members()
        if (said.flag("truncated")) return null
        return said.list("tree").filter { it.text("type") == "blob" }.associate { it.text("path") to Listed(sha(it), it.number("size")) }
    }

    /** The file [path] of the [commit], and null where there is none. */
    fun fileAt(commit: String, path: String): Pair<Listed, () -> ByteArray>? {
        val answer = get("$at/contents/$path?ref=$commit")
        if (answer.status == NOT_THERE) return null
        // A folder is a list.
        val said = answer.done().json() as? JsonObject ?: return null
        val sha = sha(said)
        val there = said.textOrNull("content")?.takeIf { said.textOrNull("encoding") == "base64" }
        return Listed(sha, said.number("size")) to { there?.let { decoded(it, sha) } ?: file(sha) }
    }

    /** The commits of the branch that changed the file [path], the last first: the [page], counted from 1, of [MOST_A_PAGE] at a time. */
    fun commitsOf(path: String, page: Int): List<String> {
        val answer = get("$at/commits?sha=${GitHubUrl.inQuery(branch)}&path=${GitHubUrl.inQuery(path)}&per_page=$MOST_A_PAGE&page=$page")
        if (answer.status == CONFLICT || answer.status == NOT_THERE) return emptyList()
        return (answer.done().json() as? JsonArray ?: throw GitHubTrouble.Strange("no list of commits")).map { sha(it.members()) }
    }

    /** Has [take] read the files of the [commit], and every other of the repository, as a zip that is made as it comes. */
    fun archive(commit: String, take: (InputStream) -> Unit) {
        approval.send { Ask("GET", GitHubUrl.api("$at/zipball/$commit"), it, withinMs = Ask.ARCHIVE_MS, take = take) }.done()
    }

    private fun decoded(content: String, sha: String): ByteArray {
        val bytes = try {
            Base64.getMimeDecoder().decode(content)
        } catch (_: IllegalArgumentException) {
            throw GitHubTrouble.Strange("a file that is no base64")
        }
        if (blobSha(bytes) != sha) throw GitHubTrouble.Strange("another file than the one asked for")
        return bytes
    }

    protected fun get(path: String): Answer = approval.send { Ask("GET", GitHubUrl.api(path), it) }

    protected fun sha(said: JsonObject): String = said.text("sha").takeIf(SHA::matches) ?: throw GitHubTrouble.Strange("a sha of an unknown shape")

    companion object {
        const val MOST_A_PAGE = 20
        internal const val CONFLICT = 409
        private const val NOT_THERE = 404
        private val SHA = Regex("[0-9a-f]{40}")
    }
}
