package campuslife.android.backup

import android.util.Log
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitReading
import campuslife.android.github.GitReading.Listed
import campuslife.android.github.NotTaken
import campuslife.owner.BackupShape
import campuslife.owner.Refusal
import campuslife.owner.Refused
import campuslife.owner.StoredFile
import campuslife.owner.blobSha
import campuslife.owner.isOfRow
import campuslife.owner.readManifest
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** A [commit] of the repository, and what it says of the backup in it; [why] it has none that can be restored, where that shows already. */
data class Stored(val commit: String, val said: Said?, val why: Refusal?) {
    /** The backup of [rows] records that the phone called [phone] made [at]. Every word of it is the repository's. */
    data class Said(val rows: Long, val at: String, val phone: String, val epoch: String, val changeSeq: Long)
}

/** There is less room on the phone than the backup takes. */
class NoRoom : Exception("no room for the backup")

/**
 * Reads the backups of one repository through [git] (packages/api-contracts/backup/README.md, "읽기"), and keeps the files of one in
 * [spool] until it is closed. What the files say is not looked at here: that they are the very bytes of the commit is.
 * [goesOn] is called all the time and throws when the work is to stop.
 */
class BackupReading(private val git: GitReading, private val spool: File, private val sleep: (ms: Long) -> Unit, private val goesOn: () -> Unit) : AutoCloseable {
    /** The commit at the head of the default branch; null in a repository without one. */
    fun newest(): Stored? = git.head()?.let(::at)

    fun at(commit: String): Stored {
        val file = git.fileAt(commit, BackupShape.MANIFEST)?.let { (listed, read) -> StoredFile(listed.size, read) }
        return try {
            val manifest = readManifest(file)
            Stored(commit, Stored.Said(manifest.rows, manifest.backedUpAt, manifest.deviceName, manifest.epoch, manifest.changeSeq), null)
        } catch (refused: Refused) {
            Stored(commit, null, refused.why)
        }
    }

    /** Commits that changed the backup, the last first, and whether there are [more] than these. */
    class Page(val backups: List<Stored>, val more: Boolean)

    /** The [page], counted from 1, of the backups before [newest]. */
    fun earlier(page: Int, newest: Stored?): Page {
        val commits = git.commitsOf(BackupShape.MANIFEST, page)
        val backups = commits.filter { it != newest?.commit }.map { at(it) }
        // The head may have come after the commit that made its backup.
        val isThere = page == 1 && newest?.said != null && backups.firstOrNull()?.said == newest.said
        return Page(if (isThere) backups.drop(1) else backups, more = commits.size == GitReading.MOST_A_PAGE)
    }

    /** The [files] of a backup by their path, and how many bytes the [others] of the repository are, which come along; null where that is not told. */
    class Contents(val commit: String, val files: Map<String, Listed>, val others: Long?) {
        val bytes: Long = files.values.sumOf { it.size }
    }

    fun contentsOf(commit: String): Contents {
        val tree = git.treeOf(commit)
        val all = git.everyFile(tree) ?: return Contents(commit, walked(tree), others = null)
        val (ours, others) = all.entries.partition { isOfBackup(it.key) }
        return Contents(commit, ours.associate { it.toPair() }, others.sumOf { it.value.size })
    }

    private fun isOfBackup(path: String): Boolean = path == BackupShape.MANIFEST || isOfRow(path)

    /** The files of the backup, folder by folder: one list of them all would leave some out. */
    private fun walked(tree: String): Map<String, Listed> {
        val files = HashMap<String, Listed>()
        var folders = 0
        fun walk(sha: String, within: String) {
            if (++folders > MOST_FOLDERS || files.size > MOST_FILES) throw GitHubTrouble.Strange("more folders than a backup has")
            val folder = git.folder(sha)
            for ((name, entry) in folder.entries) {
                val path = "$within$name"
                if (entry.isFolder) {
                    if (path == BackupShape.FOLDER || "$path/".startsWith("${BackupShape.FOLDER}/${BackupShape.ROWS}/")) walk(entry.sha, "$path/")
                } else if (isOfBackup(path)) {
                    folder.sizes[name]?.let { files[path] = Listed(entry.sha, it) }
                }
            }
        }
        walk(tree, "")
        return files
    }

    /** How a [fetch] goes: [done] of [all] files are here, and GitHub wants no request for [waits] seconds. */
    data class Progress(val done: Int, val all: Int, val waits: Long = 0)

    /**
     * Fetches the files of [contents], in one zip and what that leaves out one by one, each of them as the commit has it. One that is longer
     * than a file of its kind may be is not fetched: whoever reads it is told its size first.
     */
    fun fetch(contents: Contents, tell: (Progress) -> Unit): Map<String, StoredFile> {
        val missing = contents.files.filterTo(LinkedHashMap()) { (path, file) -> file.size <= mostOf(path) }
        val all = missing.size
        // One that is not there has no room at all.
        val beside = spool.parentFile!!.also { it.mkdirs() }
        if (beside.usableSpace < missing.values.sumOf { it.size } * COPIES + ROOM) throw NoRoom()
        val kept = Spool()
        fun keep(path: String, bytes: ByteArray) {
            kept.add(path, bytes)
            missing -= path
            tell(Progress(all - missing.size, all))
        }
        tell(Progress(0, all))
        if (missing.isNotEmpty()) git.archive(contents.commit) { unpack(it, missing, mostInflated(contents), ::keep) }
        for ((path, file) in missing.toList()) keep(path, waiting({ tell(Progress(all - missing.size, all, it)) }) { git.file(file.sha) })
        return contents.files.mapValues { (path, file) -> StoredFile(file.size) { kept.read(path) } }
    }

    private fun mostOf(path: String): Int = if (path == BackupShape.MANIFEST) BackupShape.MANIFEST_BYTES else BackupShape.ROW_BYTES

    /** A file may be longer in the zip than in the commit, as `.gitattributes` has it, but not by any length. */
    private fun mostInflated(contents: Contents): Long = (contents.bytes + (contents.others ?: UNTOLD)) * 2 + ROOM

    /** Takes the files [missing] out of the zip in [stream]. Nothing it says of them is believed, its own sizes either. */
    private fun unpack(stream: InputStream, missing: Map<String, Listed>, most: Long, keep: (String, ByteArray) -> Unit) {
        val buffer = ByteArray(BUFFER_BYTES)
        var left = most
        try {
            val zip = ZipInputStream(stream)
            while (missing.isNotEmpty()) {
                val entry = zip.nextEntry ?: return
                // The folder at the top is called after the account and the repository.
                val path = entry.name.substringAfter('/')
                val wanted = missing[path]
                val bytes = wanted?.let { ByteArrayOutputStream(it.size.toInt()) }
                while (true) {
                    goesOn()
                    val count = zip.read(buffer)
                    if (count < 0) break
                    left -= count
                    if (left < 0) return Unit.also { Log.w(TAG, "the zip holds more than the commit") }
                    if (bytes != null && bytes.size() <= wanted.size) bytes.write(buffer, 0, count)
                }
                if (bytes != null && bytes.size().toLong() == wanted.size) bytes.toByteArray().let { if (blobSha(it) == wanted.sha) keep(path, it) }
            }
        } catch (_: ZipException) {
            Log.w(TAG, "the zip cannot be read on")
        } catch (_: IllegalArgumentException) {
            Log.w(TAG, "the zip has a name that is no text")
        }
    }

    private fun <T> waiting(tell: (seconds: Long) -> Unit, ask: () -> T): T {
        while (true) {
            try {
                return ask()
            } catch (limited: GitHubTrouble.Limited) {
                for (left in limited.seconds downTo 1) {
                    goesOn()
                    tell(left)
                    sleep(1_000)
                }
            }
        }
    }

    /** The files that are here, one after the other in one file of the phone. */
    private inner class Spool {
        private val places = HashMap<String, Pair<Long, Int>>()

        private val file = on { RandomAccessFile(spool, "rw").also { opened = it; it.setLength(0) } }

        fun add(path: String, bytes: ByteArray) = on {
            val at = file.length()
            file.seek(at)
            file.write(bytes)
            places[path] = at to bytes.size
        }

        fun read(path: String): ByteArray = on {
            val (at, size) = places.getValue(path)
            file.seek(at)
            ByteArray(size).also(file::readFully)
        }

        /** What fails on the phone is no failure of the connection. */
        private fun <T> on(work: () -> T): T = try {
            work()
        } catch (failure: IOException) {
            throw NotTaken(failure)
        }
    }

    private var opened: RandomAccessFile? = null

    override fun close() {
        opened?.close()
        spool.delete()
    }

    private companion object {
        const val TAG = "BackupReading"
        const val BUFFER_BYTES = 64 * 1024

        /** The files as they come, and the database made of them with its journal. */
        const val COPIES = 4
        const val ROOM = 32L * 1024 * 1024

        /** What the other files of a repository may be that GitHub does not list at once. */
        const val UNTOLD = 4L * 1024 * 1024 * 1024
        const val MOST_FOLDERS = 20_000
        const val MOST_FILES = 300_000
    }
}
