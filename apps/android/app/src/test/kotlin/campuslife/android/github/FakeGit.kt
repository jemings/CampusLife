package campuslife.android.github

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.TreeMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The commits of one repository of [FakeGitHub], by git's own rules and GitHub's documentation of its git database, 2027-01-02.
 * It shares no code with the app, whose shas it is to judge. A test that changes [files] has another program commit that.
 */
class FakeGit(private val branch: () -> String) {
    private class Entry(val mode: String, val sha: String)

    private class Commit(val tree: String, val parents: List<String>, val message: String)

    private val blobs = HashMap<String, ByteArray>()
    private val trees = HashMap<String, Map<String, Entry>>()
    private val commits = HashMap<String, Commit>()
    private val refs = HashMap<String, String>()

    /** The files of the default branch, all of them texts. */
    val files = mutableMapOf<String, String>()
    private var committed = emptyMap<String, String>()

    /** What a tree becomes in place of what was asked for, as if GitHub had made another. */
    var makesOf: (String) -> String = { it }

    /** What a listing says it left out. */
    var truncates: (path: String) -> Boolean = { false }

    /** Whether a listing of everything under a folder leaves some out, as one of more than 100,000 files does. */
    var truncatesAll = false

    /** What the zip of a commit has of a file, as `.gitattributes` may have it: other bytes, or none. */
    var zips: (path: String, bytes: ByteArray) -> ByteArray? = { _, bytes -> bytes }

    /** What is sent in place of a zip. */
    var archive: ((OutputStream) -> Unit)? = null

    /** How much of the last zip was read. */
    var archiveRead = 0L

    /** Which writes, as "POST trees", are answered with the 409 that the documentation has for each of [WRITES]: another writes just then. */
    var conflicts: (write: String) -> Boolean = { false }

    /** The commits of the default branch, the last first. */
    fun history(): List<String> {
        commitFiles()
        return generateSequence(refs[branch()]) { commits.getValue(it).parents.firstOrNull() }.toList()
    }

    /** The files of a [commit], by their path. */
    fun filesOf(commit: String): Map<String, String> = flat(commits.getValue(commit).tree).mapValues { blobs.getValue(it.value.sha).decodeToString() }

    fun shaAt(commit: String, path: String): String? =
        path.split('/').fold(commits.getValue(commit).tree as String?) { tree, name -> tree?.let { trees[it]?.get(name)?.sha } }

    fun treeOf(commit: String): String = commits.getValue(commit).tree

    /** The [tree] with nothing of the [name] at its top. */
    fun without(tree: String, name: String): String = write(flat(tree).filterKeys { it.substringBefore('/') != name })

    /** GitHub lets go of what no branch leads to. */
    fun collectGarbage() {
        val kept = HashSet<String>()
        fun keep(tree: String) {
            if (kept.add(tree)) trees[tree]?.values?.forEach { if (it.mode == "040000") keep(it.sha) else kept += it.sha }
        }
        refs.values.forEach { ref -> generateSequence(listOf(ref)) { all -> all.flatMap { commits.getValue(it).parents }.ifEmpty { null } }.flatten().forEach { kept += it; keep(commits.getValue(it).tree) } }
        listOf(blobs, trees, commits).forEach { objects -> objects.keys.retainAll(kept) }
    }

    /** Another branch at the head of the default one. */
    fun branchOff(name: String) {
        commitFiles()
        refs[branch()]?.let { refs[name] = it }
    }

    fun answer(method: String, rest: List<String>, body: JsonObject?): Answer? {
        commitFiles()
        val write = "$method ${if (rest.first() == "git") rest[1] else rest.first()}"
        if (write in WRITES && conflicts(write)) return said(409, "Conflict")
        if (rest.first() == "contents" && method == "PUT") return putFile(rest.drop(1).joinToString("/"), body!!)
        if (rest.first() != "git") return null
        if (refs.isEmpty()) return said(409, "Git Repository is empty.")
        val what = rest.drop(2).joinToString("/")
        return when ("$method ${rest[1]}") {
            "GET ref" -> refs[what.removePrefix("heads/")]?.let { ref(what, it) } ?: missing()
            "GET commits" -> commits[what]?.let { answer(200, commitJson(what, it)) } ?: missing()
            "GET trees" -> if (what.endsWith("?recursive=1")) everyFile(what.substringBefore('?')) else (trees[what] ?: commits[what]?.let { trees[it.tree] })?.let { answer(200, treeJson(what, it)) } ?: missing()
            "GET blobs" -> blobs[what]?.let { answer(200, blobJson(what, it)) } ?: missing()
            "POST blobs" -> made(body!!.let { if (it["encoding"]?.jsonPrimitive?.content == "base64") Base64.getDecoder().decode(it.text("content")) else it.text("content").encodeToByteArray() }.let(::keep))
            "POST trees" -> newTree(body!!)
            "POST commits" -> newCommit(body!!)
            "PATCH refs" -> move(what, body!!)
            else -> null
        }
    }

    /** What is read of a branch or a commit as a whole. */
    fun answer(rest: List<String>, query: Map<String, String>): Answer? {
        commitFiles()
        return when (rest.first()) {
            "commits" -> if (refs.isEmpty()) said(409, "Git Repository is empty.") else commitsOf(query.getValue("sha"), query.getValue("path"), query.getValue("per_page").toInt(), query.getValue("page").toInt())
            "zipball" -> commits[rest[1]]?.let { Answer(200, emptyMap(), zip(rest[1])) } ?: missing()
            "contents" -> contentsAt(query.getValue("ref"), rest.drop(1).joinToString("/"))
            else -> null
        }
    }

    private fun commitsOf(branch: String, path: String, size: Int, page: Int): Answer {
        val from = refs[branch] ?: return missing()
        val changed = generateSequence(from) { commits.getValue(it).parents.firstOrNull() }
            .filter { commit -> shaAt(commit, path) != commits.getValue(commit).parents.firstOrNull()?.let { shaAt(it, path) } }
        return FakeGitHub.answer(200, buildJsonArray {
            for (commit in changed.drop((page - 1) * size).take(size)) add(buildJsonObject {
                put("sha", commit)
                putJsonObject("commit") { put("message", commits.getValue(commit).message) }
            })
        })
    }

    private fun contentsAt(commit: String, path: String): Answer {
        val sha = commits[commit]?.let { shaAt(commit, path) } ?: return missing()
        val bytes = blobs[sha] ?: return FakeGitHub.answer(200, JsonArray(emptyList()))
        return answer(200, blobJson(sha, bytes))
    }

    /** As `git archive` has it: every file under one folder, which has the name of the repository. */
    private fun zip(commit: String): ByteArray = ByteArrayOutputStream().also { out ->
        archive?.let { return@also it(out) }
        ZipOutputStream(out).use { zip ->
            val top = "synthetic-repo-${commit.take(7)}"
            zip.putNextEntry(ZipEntry("$top/"))
            for ((path, entry) in TreeMap(flat(commits.getValue(commit).tree))) {
                val bytes = zips(path, blobs.getValue(entry.sha)) ?: continue
                zip.putNextEntry(ZipEntry("$top/$path"))
                zip.write(bytes)
            }
        }
    }.toByteArray()

    /** A file that is no text, or too much of one, as another program commits it over what is there. */
    fun commit(path: String, bytes: ByteArray) {
        commitFiles()
        val from = refs.getValue(branch())
        refs[branch()] = keep(Commit(write(TreeMap(flat(commits.getValue(from).tree) + (path to Entry("100644", keep(bytes))))), listOf(from), "synthetic"))
        checkOut()
    }

    private fun newTree(asked: JsonObject): Answer {
        val base = asked["base_tree"]?.jsonPrimitive?.content
        val all = TreeMap(if (base == null) emptyMap() else flat(trees[base]?.let { base } ?: commits[base]?.tree ?: return missing()))
        for (entry in asked.getValue("tree").jsonArray.map { it.jsonObject }) {
            val path = entry.text("path")
            if (entry["sha"] == JsonNull) {
                all.remove(path) ?: return said(422, "GitRPC::BadObjectState")
                continue
            }
            if (entry.text("mode") !in MODES || entry.text("type") != "blob" || ("sha" in entry) == ("content" in entry)) return said(422, "tree.$path is not an entry")
            val above = path.indices.filter { path[it] == '/' }.map { path.take(it) }
            if (path.split('/').any { it in setOf("", ".", "..", ".git") } || above.any { it in all } || all.ceilingKey("$path/")?.startsWith("$path/") == true) return said(422, "tree.$path is in the way of another")
            val sha = entry["sha"]?.jsonPrimitive?.content ?: keep(entry.text("content").encodeToByteArray())
            if (sha !in blobs) return said(422, "tree.sha $sha is not a valid blob")
            all[path] = Entry(entry.text("mode"), sha)
        }
        return answer(201, makesOf(write(all)).let { treeJson(it, trees.getValue(it)) })
    }

    private fun newCommit(asked: JsonObject): Answer {
        val parents = asked["parents"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        if (asked.text("tree") !in trees || parents.any { it !in commits }) return said(422, "Tree SHA or a parent does not exist")
        val made = Commit(asked.text("tree"), parents, asked.text("message"))
        return answer(201, commitJson(keep(made), made))
    }

    /** As `git push` without force: a branch goes on only to what has it among its parents. */
    private fun move(ref: String, asked: JsonObject): Answer {
        val name = ref.removePrefix("heads/")
        val from = refs[name] ?: return said(422, "Reference does not exist")
        val to = asked.text("sha")
        if (to !in commits) return said(422, "Object does not exist")
        check(asked["force"] != JsonPrimitive(true)) { "nothing is forced" }
        if (generateSequence(listOf(to)) { all -> all.flatMap { commits.getValue(it).parents }.ifEmpty { null } }.none { from in it }) return said(422, "Update is not a fast forward")
        refs[name] = to
        checkOut()
        return ref(ref, to)
    }

    private fun putFile(path: String, asked: JsonObject): Answer {
        if (path in files && "sha" !in asked) return said(422, "\"sha\" wasn't supplied.")
        files[path] = Base64.getDecoder().decode(asked.text("content")).decodeToString()
        commitFiles(asked.text("message"))
        return answer(201, buildJsonObject { putJsonObject("commit") { put("sha", refs.getValue(branch())) } })
    }

    /** What a test put into [files] is a commit that another made. */
    private fun commitFiles(message: String = "synthetic") {
        if (files == committed) return
        val tree = write(TreeMap(files.mapValues { (_, text) -> Entry("100644", keep(text.encodeToByteArray())) }))
        refs[branch()] = keep(Commit(tree, listOfNotNull(refs[branch()]), message))
        committed = files.toMap()
    }

    private fun checkOut() {
        files.clear()
        refs[branch()]?.let { files += filesOf(it) }
        committed = files.toMap()
    }

    private fun write(all: Map<String, Entry>): String {
        val entries = TreeMap<String, Entry>()
        all.entries.groupBy { it.key.substringBefore('/') }.forEach { (name, within) ->
            val file = within.singleOrNull { it.key == name }
            entries[name] = file?.value ?: Entry("040000", write(within.associate { it.key.substringAfter('/') to it.value }))
        }
        val body = entries.entries.sortedBy { (name, entry) -> latin(name.encodeToByteArray()) + if (entry.mode == "040000") "/" else "" }.map { (name, entry) ->
            "${entry.mode.trimStart('0')} $name".encodeToByteArray() + 0 + entry.sha.chunked(2).map { it.toInt(16).toByte() }
        }.fold(ByteArray(0), ByteArray::plus)
        return sha("tree", body).also { trees[it] = entries }
    }

    private fun flat(tree: String): Map<String, Entry> = trees.getValue(tree).entries.flatMap { (name, entry) ->
        if (entry.mode == "040000") flat(entry.sha).map { (path, held) -> "$name/$path" to held } else listOf(name to entry)
    }.toMap()

    private fun keep(bytes: ByteArray): String = sha("blob", bytes).also { blobs[it] = bytes }

    private fun keep(commit: Commit): String = sha("commit", "${commit.tree} ${commit.parents} ${commit.message} ${commits.size}".encodeToByteArray()).also { commits[it] = commit }

    private fun ref(name: String, sha: String) = answer(200, buildJsonObject {
        put("ref", "refs/$name")
        putJsonObject("object") {
            put("type", "commit")
            put("sha", sha)
        }
    })

    private fun commitJson(sha: String, commit: Commit) = buildJsonObject {
        put("sha", sha)
        put("message", commit.message)
        putJsonObject("tree") { put("sha", commit.tree) }
        putJsonArray("parents") { commit.parents.forEach { parent -> addJsonObject { put("sha", parent) } } }
    }

    private fun everyFile(tree: String): Answer = if (tree !in trees) missing() else answer(200, buildJsonObject {
        put("sha", tree)
        put("truncated", truncatesAll)
        putJsonArray("tree") {
            fun list(sha: String, within: String): Unit = trees.getValue(sha).forEach { (name, entry) ->
                addJsonObject {
                    put("path", "$within$name")
                    put("mode", entry.mode)
                    put("type", if (entry.mode == "040000") "tree" else "blob")
                    put("sha", entry.sha)
                    blobs[entry.sha]?.let { put("size", it.size) }
                }
                if (entry.mode == "040000" && !truncatesAll) list(entry.sha, "$within$name/")
            }
            list(tree, "")
        }
    })

    private fun treeJson(sha: String, tree: Map<String, Entry>) = buildJsonObject {
        put("sha", sha)
        put("truncated", truncates(sha))
        putJsonArray("tree") {
            for ((name, entry) in tree) addJsonObject {
                put("path", name)
                put("mode", entry.mode)
                put("type", if (entry.mode == "040000") "tree" else "blob")
                put("sha", entry.sha)
                blobs[entry.sha]?.let { put("size", it.size) }
            }
        }
    }

    private fun blobJson(sha: String, bytes: ByteArray) = buildJsonObject {
        put("sha", sha)
        put("size", bytes.size)
        put("encoding", "base64")
        put("content", Base64.getMimeEncoder(60, "\n".encodeToByteArray()).encodeToString(bytes) + "\n")
    }

    private fun made(sha: String) = answer(201, buildJsonObject { put("sha", sha) })

    private fun missing() = said(404, "Not Found")

    private fun said(status: Int, message: String) = answer(status, FakeGitHub.message(message))

    private fun answer(status: Int, body: JsonObject) = FakeGitHub.answer(status, body)

    companion object {
        val WRITES = setOf("PUT contents", "POST blobs", "POST trees", "POST commits", "PATCH refs")
        private val MODES = setOf("100644", "100755", "120000")

        private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

        private fun latin(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1)

        private fun sha(kind: String, body: ByteArray): String =
            MessageDigest.getInstance("SHA-1").digest("$kind ${body.size}".encodeToByteArray() + 0 + body).joinToString("") { "%02x".format(it) }
    }
}
