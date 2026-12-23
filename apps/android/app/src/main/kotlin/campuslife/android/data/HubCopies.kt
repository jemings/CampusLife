package campuslife.android.data

import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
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
 * before the name was, and `<sha256>.part` the first bytes of one being fetched. [mostBytes] bounds every file here,
 * copies and parts alike; the ones opened or written longest ago go first, and go too when the volume has no room for a
 * fetch. A part a [Fetch] is writing never goes that way, and no other file goes for a fetch ahead of its need.
 */
open class HubCopies(
    private val dir: File,
    private val clock: Clock,
    private val mostBytes: Long = MOST_BYTES,
    /** The bytes the folder's volume can still take. */
    private val room: () -> Long = { dir.mkdirs(); dir.usableSpace },
) {
    /**
     * What every operation of a taken [Fetch] throws: a [clear], or a [prune] that dropped its part, came, and the
     * fetch writes and keeps nothing more. Its caller ends the open on that one judgement, as [Fetch] makes it.
     */
    class Taken internal constructor() : RuntimeException("a clear or a prune took the fetch")

    /** [Fetch.keep] of a fetch ahead throws it when other files took the place it had found. */
    class NoPlace internal constructor() : RuntimeException("other files took the place of the fetch")

    /** What the folder knows of a [Fetch] while it runs. */
    private class Writing {
        /** A [clear], or a [prune] that dropped the part, came: the fetch writes and keeps nothing more. */
        var taken = false

        /** The Blob's size, once [Fetch.makeRoom] found room for it, until the part is kept or the fetch taken. */
        var size: Long? = null

        fun take() {
            taken = true
            size = null
        }
    }

    private val lock = Any()

    /** The fetches running now, by sha256; guarded by [lock]. */
    private val writing = HashMap<String, Writing>()

    /**
     * One fetch of a Blob into its part, from [fetching] to its end; its caller lets no other fetch of the same Blob run
     * meanwhile. A [clear], or a [prune] that drops its part, takes it: from then on it holds no room, and [check],
     * [makeRoom], [writePart] and [keep] throw [Taken], so a writer that calls [check] as it goes writes nothing more.
     * One [ahead] of its need takes only room that is free and is the first to go, until its copy is opened. [beside] is
     * the Blob whose copy never goes for this one.
     */
    inner class Fetch internal constructor(val sha256: String, private val ahead: Boolean, internal val beside: String?) {
        /** Throws [Taken] once the fetch is taken. */
        fun check(): Unit = synchronized(lock) { if (state().taken) throw Taken() }

        /** How many first bytes of the Blob the part holds. */
        fun partLength(): Long = partFile(sha256).length()

        /**
         * Whether the bytes from [from] up to the Blob's [size] fit on the volume with [ROOM_MARGIN] left over, past
         * what the other fetches still have to write. When they do not, files no fetch is writing go, those opened or
         * written longest ago first, until they do; when even all of them would not do, none goes. A copy a viewer
         * still holds open frees no space when it goes, so files may go and the answer still be no. A fetch ahead drops
         * none, and fits only within [mostBytes] too.
         */
        fun makeRoom(from: Long, size: Long): Boolean = synchronized(lock) {
            state().size = null
            if (state().taken) throw Taken()
            val needed = size - from + ROOM_MARGIN
            if (free() >= needed && !(ahead && heldWith(size - from) > mostBytes)) {
                state().size = size
                return true
            }
            if (ahead) return false
            val spare = spare(files(), this)
            if (free() + spare.sumOf { it.length() } < needed) return false
            for (file in spare) {
                if (free() >= needed) break
                file.delete()
            }
            (free() >= needed).also { fits -> if (fits) state().size = size }
        }

        /**
         * Writes into the part from byte [from]: what is past [from] goes first, so the part holds the Blob's first
         * bytes only. [write] gets the stream to write to.
         */
        fun <T> writePart(from: Long, write: (FileOutputStream) -> T): T {
            val out = synchronized(lock) {
                if (state().taken) throw Taken()
                dir.mkdirs()
                FileOutputStream(partFile(sha256), true)
            }
            return out.use {
                it.channel.truncate(from)
                write(it)
            }
        }

        fun dropPart() {
            partFile(sha256).delete()
        }

        /**
         * Names the part as the copy when its bytes hash to [sha256], and returns the copy; drops the part and returns
         * null when they hash to something else. Only a [clear] or a [prune] removes a part a fetch is writing, so a
         * part gone meanwhile is the fetch taken. The hash and the sync of the part run outside the folder's lock, so
         * opening another Blob's copy never waits for them. Files past [mostBytes] then go, never this copy, though
         * another fetch's room may take it before its reader opens it. Throws an IOException when the part cannot be
         * read, synced or named.
         */
        fun keep(): File? {
            check()
            val part = partFile(sha256)
            if (!part.isFile) throw Taken()
            val digest = try {
                digestOf(part)
            } catch (missing: FileNotFoundException) {
                if (part.isFile) throw missing
                throw Taken()
            }
            if (digest != sha256) {
                part.delete()
                return null
            }
            try {
                force(part)
            } catch (missing: NoSuchFileException) {
                throw Taken()
            }
            return synchronized(lock) {
                state().size = null
                if (state().taken || !part.isFile) throw Taken()
                if (ahead && heldWith(0) > mostBytes) {
                    part.delete()
                    throw NoPlace()
                }
                val copy = copyFile(sha256)
                Files.move(part.toPath(), copy.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                forceDirectory()
                copy.setLastModified(if (ahead) unseen() else clock.millis())
                trim(this)
                copy
            }
        }

        private fun state(): Writing = writing.getValue(sha256)
    }

    /**
     * Runs [fetch] on a [Fetch] of [sha256], [beside] as it has it: the folder counts its part as being written until
     * [fetch] returns. One ahead of its need has [aheadSince], the [clears] there were when it was thought of, and is
     * [Taken] when there was another since.
     */
    fun <T> fetching(sha256: String, aheadSince: Long? = null, beside: String? = null, fetch: (Fetch) -> T): T {
        require(isSha256(sha256)) { "not a sha256: $sha256" }
        synchronized(lock) {
            if (aheadSince != null && aheadSince != clears) throw Taken()
            check(writing.putIfAbsent(sha256, Writing()) == null) { "two fetches of $sha256 at once" }
        }
        try {
            return fetch(Fetch(sha256, ahead = aheadSince != null, beside))
        } finally {
            synchronized(lock) {
                writing.remove(sha256)
                if (aheadSince != null) partFile(sha256).let { if (it.isFile) it.setLastModified(unseen()) }
            }
        }
    }

    /** The copy of [sha256], marked as opened now; null when there is none. */
    fun copy(sha256: String): File? = synchronized(lock) { look(sha256)?.also { it.setLastModified(clock.millis()) } }

    /** The copy of [sha256], as it is; null when there is none. */
    fun look(sha256: String): File? = copyFile(sha256).takeIf { it.isFile }

    /**
     * The time of a file fetched ahead: before that of every file opened, and the earlier the later it came. Pages are
     * fetched ahead in the order they are read, so the one furthest off goes first.
     */
    private fun unseen(): Long = if (campuslife.android.data.Mutants.on("ahead-first-out")) clock.millis() - 315_360_000_000L else maxOf(0L, UNSEEN_MS - clock.millis())

    /**
     * Drops each copy and part of a Blob not in [named], and anything else in the folder; a fetch whose part goes is
     * taken. [named] runs only when the folder holds something.
     */
    fun prune(named: () -> Set<String>) {
        if (files().isEmpty()) return
        val kept = named()
        synchronized(lock) {
            for (file in files()) {
                val sha256 = file.name.removeSuffix(PART)
                if (isSha256(sha256) && sha256 in kept) continue
                file.delete()
                if (file.name.endsWith(PART)) writing[sha256]?.take()
            }
        }
    }

    /** How many times [clear] ran, so what was read from the copies before can be told apart. */
    @Volatile
    var clears: Long = 0
        private set

    /** Drops every copy and part, as the user's "clear downloaded material" and a move to another Hub do. */
    fun clear(): Unit = synchronized(lock) {
        clears++
        for (state in writing.values) state.take()
        for (file in files()) file.delete()
    }

    /**
     * Whether the volume has less than [ROOM_MARGIN] left. After a write, sync or name failed, this tells a full volume
     * (ENOSPC) from other failures alike on the JDK and on ART, whose IOExceptions word and wrap the errno differently.
     */
    fun shortOfRoom(): Boolean = room() < ROOM_MARGIN

    /** Puts [file]'s bytes on the disk; a file gone meanwhile throws NoSuchFileException. */
    protected open fun force(file: File) {
        FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
    }

    /** Puts the folder's names on the disk, as [BlobFiles] does after naming its copies. */
    protected open fun forceDirectory() {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    /** The room left once the fetches running have written the rest of what they made room for. */
    private fun free(): Long = room() - coming()

    /** What the fetches running still have to write of what they made room for. */
    private fun coming(): Long = writing.entries.sumOf { (sha256, state) ->
        state.size?.let { maxOf(0L, it - partFile(sha256).length()) } ?: 0L
    }

    /** The bytes the folder has once the fetches running are done, and [more] came. */
    private fun heldWith(more: Long): Long = files().sumOf { it.length() } + coming() + more

    private fun trim(opening: Fetch) {
        val files = files()
        var bytes = files.sumOf { it.length() }
        for (file in spare(files, opening)) {
            if (bytes <= mostBytes) return
            bytes -= file.length()
            file.delete()
        }
    }

    /** The files that may go to make room for [fetch], oldest first: none of its own or of what it is beside, and no part a fetch is writing. */
    private fun spare(files: List<File>, fetch: Fetch): List<File> = files
        .filter { file -> file.name.removeSuffix(PART).let { it != fetch.sha256 && it != fetch.beside && !(file.name.endsWith(PART) && it in writing) } }
        .sortedBy { it.lastModified() }

    private fun files(): List<File> = dir.listFiles()?.filter { it.isFile }.orEmpty()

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
         * The most bytes the copies and parts take, 500 MB. Not measured: how much a phone can spare and how often
         * material is opened again is for #53 to find on a real device.
         */
        const val MOST_BYTES = 500_000_000L

        /**
         * The bytes a fetch leaves free on the volume past what the fetches running still have to write, 200 MB, so
         * the sync cache and the Outbox can still write. Not measured: what Room and the rest of the app need when the
         * volume is nearly full is for #53.
         */
        const val ROOM_MARGIN = 200_000_000L

        /** What the time of a file fetched ahead and the time it came add up to: until 2065 it is years before any opened. */
        private const val UNSEEN_MS = 3_000_000_000_000L

        private const val PART = ".part"
        private const val BUFFER_BYTES = 64 * 1024
    }
}
