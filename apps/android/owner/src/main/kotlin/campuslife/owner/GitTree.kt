package campuslife.owner

import java.security.MessageDigest

/** What a folder of a commit holds under a name: a file, or a folder, by git's [mode] and the [sha] of its object. */
data class GitEntry(val mode: String, val sha: String) {
    val isFolder: Boolean get() = mode == FOLDER

    companion object {
        /** GitHub's API writes `040000`, and git's own tree object, which the sha is of, this. */
        const val FOLDER = "40000"
        const val FILE = "100644"
    }
}

/** What the folder of the tree [sha], at [path] of a commit, holds by name. */
fun interface GitListing {
    fun of(path: String, sha: String): Map<String, GitEntry>
}

/** The sha git gives a file of these [bytes]. */
fun blobSha(bytes: ByteArray): String = objectSha("blob", bytes)

/** The sha git gives a folder that holds [entries]. */
fun treeSha(entries: Map<String, GitEntry>): String {
    val parts = entries.map { (name, entry) -> Named((if (entry.isFolder) "$name/" else name).encodeToByteArray(), name, entry) }
    val body = parts.sorted().map { "${it.entry.mode} ${it.name}\u0000".encodeToByteArray() + bytesOf(it.entry.sha) }
    return objectSha("tree", ByteArray(body.sumOf { it.size }).also { whole -> body.fold(0) { at, part -> part.copyInto(whole, at); at + part.size } })
}

/** An entry at its place in a tree: by the bytes of its name, a folder's as if it ended in a slash. */
private class Named(private val key: ByteArray, val name: String, val entry: GitEntry) : Comparable<Named> {
    override fun compareTo(other: Named): Int {
        for (at in 0 until minOf(key.size, other.key.size)) {
            val apart = (key[at].toInt() and 0xff) - (other.key[at].toInt() and 0xff)
            if (apart != 0) return apart
        }
        return key.size - other.key.size
    }
}

private fun objectSha(kind: String, body: ByteArray): String = MessageDigest.getInstance("SHA-1").run {
    update("$kind ${body.size}\u0000".encodeToByteArray())
    digest(body).hex()
}

private fun bytesOf(hex: String) = ByteArray(hex.length / 2) { ((hex[it * 2].digitToInt(16) shl 4) or hex[it * 2 + 1].digitToInt(16)).toByte() }

/** Every folder of a commit of these [files], by its path; "" is the top. git knows no empty folder but that. */
internal fun foldersOf(files: Map<String, ByteArray>): Map<String, Map<String, GitEntry>> {
    val folders = HashMap<String, MutableMap<String, GitEntry>>()
    fun at(path: String): MutableMap<String, GitEntry> = folders[path] ?: run {
        if (path.isNotEmpty()) at(path.substringBeforeLast('/', ""))
        HashMap<String, GitEntry>().also { folders[path] = it }
    }
    at("")
    for ((path, bytes) in files) at(path.substringBeforeLast('/', ""))[path.substringAfterLast('/')] = GitEntry(GitEntry.FILE, blobSha(bytes))
    for (path in folders.keys.sortedByDescending { path -> path.count { it == '/' } }) {
        if (path.isNotEmpty()) folders.getValue(path.substringBeforeLast('/', ""))[path.substringAfterLast('/')] = GitEntry(GitEntry.FOLDER, treeSha(folders.getValue(path)))
    }
    return folders
}
