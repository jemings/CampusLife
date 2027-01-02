package campuslife.android.github

import campuslife.owner.GitEntry
import campuslife.owner.blobSha
import java.util.Base64
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The commits, folders and files of the repository of [place], and its default branch, as GitHub's git database gives and takes them.
 * Everything throws [GitHubTrouble].
 */
class GitDatabase(private val approval: Approval, private val place: Repositories.Standing.Fit) {
    private val at = "/repositories/${place.chosen.repository.id}"
    private val ref = "heads/${GitHubUrl.inPath(place.branch)}"

    /** The repository is not as it was looked at. [why] is that nothing may be written to it any more, if that is so. */
    class Changed(val why: Unfit?) : Exception("the repository is not as it was")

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
        val bytes = try {
            Base64.getMimeDecoder().decode(said.text("content"))
        } catch (_: IllegalArgumentException) {
            throw GitHubTrouble.Strange("a file that is no base64")
        }
        if (said.text("encoding") != "base64" || blobSha(bytes) != sha) throw GitHubTrouble.Strange("another file than the one asked for")
        return bytes
    }

    /** What a folder is to have at a path. */
    sealed interface Put {
        class Text(val bytes: ByteArray) : Put

        /** A file GitHub has by this [sha]. */
        class Blob(val sha: String) : Put

        data object Nothing : Put
    }

    /**
     * **The one way to write**: asks GitHub whether this is still the place and may be written to (D56), and only a yes gives a [Write].
     * It is good for one request. Throws [Changed] when the answer is no.
     */
    fun mayWrite(): Write = when (val now = Repositories(approval).standing()) {
        is Repositories.Standing.Refused -> throw Changed(now.why)
        is Repositories.Standing.Fit -> if (now.chosen.repository.id == place.chosen.repository.id && now.branch == place.branch) Once() else throw Changed(null)
    }

    /** One request that writes. It throws [Changed] when GitHub says that it conflicts with what another does there. */
    interface Write {
        /** Makes the top folder that [base] becomes with [changes], by path, and says its sha. */
        fun newTree(base: String, changes: List<Pair<String, Put>>): String

        /** Keeps [bytes] as a file that no folder has yet, and says its sha. */
        fun newBlob(bytes: ByteArray): String

        fun newCommit(tree: String, parent: String, message: String): String

        /** Has the branch go on to [commit]. Throws [GitHubTrouble.Invalid] when it has moved from the commit's parent. */
        fun move(commit: String)

        /** Makes the first commit of an empty repository, with [text] at [path]: a git database takes nothing before there is one. */
        fun begin(path: String, text: String, message: String)
    }

    private inner class Once : Write {
        private var isSent = false

        override fun newTree(base: String, changes: List<Pair<String, Put>>): String = made(
            "git/trees",
            buildJsonObject {
                put("base_tree", base)
                putJsonArray("tree") {
                    for ((path, put) in changes) addJsonObject {
                        put("path", path)
                        put("mode", GitEntry.FILE)
                        put("type", "blob")
                        when (put) {
                            is Put.Text -> put("content", put.bytes.decodeToString())
                            is Put.Blob -> put("sha", put.sha)
                            Put.Nothing -> put("sha", JsonNull)
                        }
                    }
                }
            },
        )

        override fun newBlob(bytes: ByteArray): String = made(
            "git/blobs",
            buildJsonObject {
                put("content", bytes.decodeToString())
                put("encoding", "utf-8")
            },
        ).also { if (it != blobSha(bytes)) throw GitHubTrouble.Strange("another file than the one sent") }

        override fun newCommit(tree: String, parent: String, message: String): String = made(
            "git/commits",
            buildJsonObject {
                put("message", message)
                put("tree", tree)
                putJsonArray("parents") { add(parent) }
            },
        )

        override fun move(commit: String) {
            val body = buildJsonObject {
                put("sha", commit)
                put("force", false)
            }
            send("PATCH", "git/refs/$ref", body)
        }

        override fun begin(path: String, text: String, message: String) {
            val body = buildJsonObject {
                put("message", message)
                put("content", Base64.getEncoder().encodeToString(text.encodeToByteArray()))
            }
            send("PUT", "contents/$path", body)
        }

        private fun made(path: String, body: JsonObject): String = sha(send("POST", path, body).json().members())

        private fun send(method: String, path: String, body: JsonObject): Answer {
            check(!isSent) { "a second write on one answer" }
            isSent = true
            val payload = GitHubConnection.jsonOf(body)
            val answer = approval.send { Ask(method, GitHubUrl.api("$at/$path"), it, payload) }
            if (answer.status == CONFLICT) throw Changed(null)
            return answer.done()
        }
    }

    private fun get(path: String): Answer = approval.send { Ask("GET", GitHubUrl.api(path), it) }

    private fun sha(said: JsonObject): String = said.text("sha").takeIf(SHA::matches) ?: throw GitHubTrouble.Strange("a sha of an unknown shape")

    private companion object {
        const val CONFLICT = 409
        const val NOT_THERE = 404
        val SHA = Regex("[0-9a-f]{40}")
    }
}
