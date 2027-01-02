package campuslife.android.data

import android.util.Log
import campuslife.owner.FileBytes
import campuslife.owner.mediaType
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

private val SHA256 = Regex("[0-9a-f]{64}")

/** Whether [text] is a sha256 as the contract writes one. */
fun isSha256(text: String): Boolean = SHA256.matches(text)

/** The originals, one file per sha256 (D2). They are the only copies there are (D50), and [delete] alone deletes one. */
open class BlobFiles(private val dir: File) {
    data class Kept(val sha256: String, val size: Long)

    private class Part(val file: File, val kept: Kept)

    private val lock = Any()

    /** The parts the [put]s going on hold, by name; every other part was abandoned (#209). Guarded by [lock]. */
    private val writing = mutableSetOf<String>()

    fun file(sha256: String): File = File(dir, sha256)

    fun has(sha256: String): Boolean = file(sha256).isFile

    /**
     * What the original [sha256] is by its bytes, with the names it came under where these say no more; null when that cannot be
     * told, as of a damaged one or one there is no reading.
     */
    fun typeOf(sha256: String, originalFilename: String? = null, declaredMime: String? = null): String? = try {
        RandomAccessFile(file(sha256), "r").use { mediaType(ReadFile(it), originalFilename, declaredMime) }
    } catch (failure: IOException) {
        Log.w(TAG, "$sha256 was not read for its type", failure)
        null
    }

    private class ReadFile(private val file: RandomAccessFile) : FileBytes {
        override val size: Long = file.length()

        override fun read(at: Long, count: Int): ByteArray = ByteArray(count).also {
            file.seek(at)
            file.readFully(it)
        }
    }

    /** The sha256 of every original here. */
    fun all(): Set<String> = names().filterTo(HashSet(), ::isSha256)

    /** When the file of [sha256] was written, which tells it from one put here later; null when there is none. */
    fun writtenMs(sha256: String): Long? = file(sha256).takeIf { it.isFile }?.lastModified()

    /**
     * Copies each of [sources] in, hashing it on the way, then puts the copies in place of any under the same sha256
     * and runs [record], which writes the rows that name them, while nothing is deleted (#136). The copies are on disk under
     * their sha256 before [record] runs.
     */
    fun <T> put(sources: List<() -> InputStream>, record: (List<Kept>) -> T): T {
        val parts = mutableListOf<Part>()
        try {
            for (source in sources) source().use { parts += copyIn(it) }
            return synchronized(lock) {
                for (part in parts) {
                    Files.move(part.file.toPath(), file(part.kept.sha256).toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
                if (parts.isNotEmpty()) syncDirectory(dir)
                record(parts.map { it.kept })
            }
        } finally {
            for (part in parts) endPart(part.file)
        }
    }

    /** Whether a [put] is copying one in. */
    val isCopying: Boolean get() = synchronized(lock) { writing.isNotEmpty() }

    /** Runs [work] while no copy goes and none comes. A transaction [work] opens is within it, never around it. */
    fun <T> hold(work: () -> T): T = synchronized(lock, work)

    /** Whether this thread is in [hold]. */
    val held: Boolean get() = Thread.holdsLock(lock)

    /**
     * Deletes the original [sha256] that was [writtenMs], and has that on disk; one put here later under the same sha256
     * stays, and none is no failure. A delete that fails throws.
     */
    fun delete(sha256: String, writtenMs: Long) = hold {
        require(isSha256(sha256)) { "$sha256 names no original" }
        if (writtenMs(sha256) == writtenMs) {
            drop(sha256)
            syncDirectory(dir)
        }
    }

    /** Deletes the parts no [put] is writing, which a process that died while copying left; returns those that failed, with why. */
    fun dropParts(): Map<String, IOException> = hold {
        val left = mutableMapOf<String, IOException>()
        for (name in names().filter { isPart(it) && it !in writing }) {
            try {
                drop(name)
            } catch (failure: IOException) {
                left[name] = failure
            }
        }
        left
    }

    /** Deletes the file [name], if there is one; a delete that fails throws. */
    protected open fun drop(name: String) {
        Files.deleteIfExists(File(dir, name).toPath())
    }

    private fun names(): List<String> {
        if (!dir.exists()) return emptyList()
        return (dir.listFiles() ?: throw IOException("cannot list $dir")).filter { it.isFile }.map { it.name }
    }

    private fun copyIn(source: InputStream): Part {
        val part = beginPart()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val size = FileOutputStream(part).use { out -> pump(source, digest, out).also { out.fd.sync() } }
            return Part(part, Kept(hex(digest), size))
        } catch (failure: Throwable) {
            endPart(part)
            throw failure
        }
    }

    private fun beginPart(): File = synchronized(lock) {
        dir.mkdirs()
        File.createTempFile(PART_PREFIX, PART_SUFFIX, dir).also { writing += it.name }
    }

    /** Deletes [part] unless it was put in place; one whose delete fails is abandoned to [dropParts]. */
    private fun endPart(part: File) = synchronized(lock) {
        part.delete()
        writing -= part.name
    }

    private fun isPart(name: String): Boolean = name.startsWith(PART_PREFIX) && name.endsWith(PART_SUFFIX)

    companion object {
        /** The name [file] would have here. */
        fun sha256Of(file: File): String = MessageDigest.getInstance("SHA-256").also { digest -> file.inputStream().use { pump(it, digest, out = null) } }.let(::hex)

        private fun pump(source: InputStream, digest: MessageDigest, out: OutputStream?): Long {
            val buffer = ByteArray(BUFFER_BYTES)
            var size = 0L
            while (true) {
                val read = source.read(buffer)
                if (read < 0) return size
                digest.update(buffer, 0, read)
                out?.write(buffer, 0, read)
                size += read
            }
        }

        private fun hex(digest: MessageDigest): String =
            digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        private const val BUFFER_BYTES = 64 * 1024
        private const val TAG = "BlobFiles"
        private const val PART_PREFIX = "incoming-"
        private const val PART_SUFFIX = ".part"
    }
}
