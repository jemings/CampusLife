package campuslife.android.data

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Clock

/** Whether [text] is a sha256 as the contract writes one: 64 lowercase hex characters, so never a path. */
fun isSha256(text: String): Boolean = SHA256.matches(text)

private val SHA256 = Regex("[0-9a-f]{64}")

/**
 * The copies of Blobs fetched from the Hub to be opened (#76 decision 5), apart from the originals of [BlobFiles]: only
 * this device's screens read them, and the Hub keeps the Blobs. A file's name is its whole state, so a restart, a cut
 * download, an epoch change or another Hub leaves nothing to mend: `<sha256>` holds bytes that hashed to it, on the disk
 * before the name was, and `<sha256>.part` the first bytes of one being fetched. [mostBytes] bounds the copies; the ones
 * opened longest ago go first, and go too when the volume has no room for a fetch.
 */
open class HubCopies(
    private val dir: File,
    private val clock: Clock,
    private val mostBytes: Long = MOST_BYTES,
    /** The bytes the folder's volume can still take. */
    private val room: () -> Long = { dir.mkdirs(); dir.usableSpace },
) {
    /** How keeping a part ended. */
    enum class Kept { KEPT, DIFFERENT, GONE }

    private val lock = Any()

    /** The copy of [sha256], marked as opened now; null when there is none. */
    fun copy(sha256: String): File? = synchronized(lock) {
        copyFile(sha256).takeIf { it.isFile }?.also { it.setLastModified(clock.millis()) }
    }

    /** How many first bytes of [sha256] a part holds. */
    fun partLength(sha256: String): Long = partFile(sha256).length()

    /**
     * Whether [bytes] more of [sha256] fit on the volume with [ROOM_MARGIN] left over. When they do not, the other
     * copies opened longest ago go until they do; when even all of them would not do, none goes.
     */
    fun makeRoom(sha256: String, bytes: Long): Boolean = synchronized(lock) {
        val needed = bytes + ROOM_MARGIN
        if (room() >= needed) return true
        val others = copies().filter { it.name != sha256 }.sortedBy { it.lastModified() }
        if (room() + others.sumOf { it.length() } < needed) return false
        for (file in others) {
            file.delete()
            if (room() >= needed) return true
        }
        room() >= needed
    }

    /**
     * Writes into the part of [sha256] from byte [from]: what is past [from] goes first, so the part holds the Blob's
     * first bytes only. [write] gets the stream to write to.
     */
    fun <T> writePart(sha256: String, from: Long, write: (FileOutputStream) -> T): T {
        val part = partFile(sha256)
        dir.mkdirs()
        return FileOutputStream(part, true).use { out ->
            out.channel.truncate(from)
            write(out)
        }
    }

    fun dropPart(sha256: String) {
        partFile(sha256).delete()
    }

    /**
     * Names the part of [sha256] as its copy when its bytes hash to [sha256], and drops it otherwise. A part a [clear]
     * or [prune] took meanwhile is [Kept.GONE]. Copies opened longest ago then go past [mostBytes], never this one.
     * Throws an IOException when the part cannot be read, synced or named.
     */
    fun keep(sha256: String): Kept = synchronized(lock) {
        val part = partFile(sha256)
        if (!part.isFile) return Kept.GONE
        if (digestOf(part) != sha256) {
            part.delete()
            return Kept.DIFFERENT
        }
        force(part)
        Files.move(part.toPath(), copyFile(sha256).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        forceDirectory()
        copyFile(sha256).setLastModified(clock.millis())
        trim(sha256)
        Kept.KEPT
    }

    /** Drops each copy and part of a Blob not in [named], and anything else in the folder. */
    fun prune(named: Set<String>): Unit = synchronized(lock) {
        for (file in files()) {
            val sha256 = file.name.removeSuffix(PART)
            if (!isSha256(sha256) || sha256 !in named) file.delete()
        }
    }

    /** Drops every copy and part, as the user's "clear downloaded material" and a move to another Hub do. */
    fun clear(): Unit = synchronized(lock) {
        for (file in files()) file.delete()
    }

    /** Puts [file]'s bytes on the disk. */
    protected open fun force(file: File) {
        FileOutputStream(file, true).use { it.fd.sync() }
    }

    /** Puts the folder's names on the disk, as [BlobFiles] does after naming its copies. */
    protected open fun forceDirectory() {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    private fun trim(opening: String) {
        val copies = copies()
        val others = copies.filter { it.name != opening }.sortedBy { it.lastModified() }
        var bytes = copies.sumOf { it.length() }
        for (file in others) {
            if (bytes <= mostBytes) return
            bytes -= file.length()
            file.delete()
        }
    }

    private fun files(): List<File> = dir.listFiles()?.filter { it.isFile }.orEmpty()

    /** The copies, not the parts: a part may be on its way in another open. */
    private fun copies(): List<File> = files().filter { isSha256(it.name) }

    private fun copyFile(sha256: String): File {
        require(isSha256(sha256)) { "not a sha256: $sha256" }
        return File(dir, sha256)
    }

    private fun partFile(sha256: String): File {
        require(isSha256(sha256)) { "not a sha256: $sha256" }
        return File(dir, sha256 + PART)
    }

    private fun digestOf(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    companion object {
        /**
         * The most bytes the copies take, 500 MB. Not measured: how much a phone can spare and how often material is
         * opened again is for #53 to find on a real device.
         */
        const val MOST_BYTES = 500_000_000L

        /**
         * The bytes a fetch leaves free on the volume, 200 MB, so the sync cache and the Outbox can still write. Not
         * measured: what Room and the rest of the app need when the volume is nearly full is for #53.
         */
        const val ROOM_MARGIN = 200_000_000L

        private const val PART = ".part"
        private const val BUFFER_BYTES = 64 * 1024
    }
}
