package campuslife.android.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** The Blob files this device keeps, one file per sha256 (decision 8). */
open class BlobFiles(private val dir: File) {
    data class Kept(val sha256: String, val size: Long)

    /** The copies [forget] deleted or tried to, and those whose delete failed, with why. */
    data class Forgotten(val copies: Set<String>, val left: Map<String, IOException>)

    private class Part(val file: File, val kept: Kept)

    private val lock = Any()

    /** The parts the [put]s going on hold, by name; every other part was abandoned (#209). Guarded by [lock]. */
    private val writing = mutableSetOf<String>()

    fun file(sha256: String): File = File(dir, sha256)

    fun has(sha256: String): Boolean = file(sha256).isFile

    /**
     * Copies each of [sources] in, hashing it on the way, then puts the copies in place of any under the same sha256
     * and runs [record], which writes the rows that name them, while no [forget] runs (#136): a row [record] writes
     * never names a copy [forget] deletes. The copies are on disk under their sha256 before [record] runs.
     */
    fun <T> put(sources: List<() -> InputStream>, record: (List<Kept>) -> T): T {
        val parts = mutableListOf<Part>()
        try {
            for (source in sources) parts += source().use(::copyIn)
            return synchronized(lock) {
                for (part in parts) {
                    Files.move(part.file.toPath(), file(part.kept.sha256).toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
                if (parts.isNotEmpty()) syncDirectory()
                record(parts.map { it.kept })
            }
        } finally {
            for (part in parts) endPart(part.file)
        }
    }

    /**
     * Runs [unname], which removes every row that names the copies it returns, then deletes those copies, while no
     * [put] runs (#136). A copy whose delete fails is left, and the others still go.
     */
    fun forget(unname: () -> Set<String>): Forgotten = synchronized(lock) {
        val copies = unname()
        Forgotten(copies, dropEach(copies))
    }

    /**
     * Deletes the copies not in [named], which reads the sha256 of every copy a row names, and the parts no [put] is
     * writing, while no [put] puts a copy in place (#209). A file with any other name stays. Returns the names whose
     * delete failed, with why; the next sweep finds them again.
     */
    fun sweep(named: () -> Set<String>): Map<String, IOException> = synchronized(lock) {
        val owned = named()
        val stored = dir.listFiles().orEmpty().filter { it.isFile }.map { it.name }
        dropEach(stored.filter { if (isSha256(it)) it !in emptySet<String>() else isPart(it) && it !in writing })
    }

    /** Holding [lock]: deletes each of [names]; returns those whose delete failed, with why. */
    private fun dropEach(names: Collection<String>): Map<String, IOException> {
        val left = mutableMapOf<String, IOException>()
        for (name in names) {
            try {
                drop(name)
            } catch (failure: IOException) {
                left[name] = failure
            }
        }
        return left
    }

    /** Whether the copy of [sha256] is here and still holds those bytes; a read that fails throws instead. */
    fun verify(sha256: String): Boolean {
        val copy = file(sha256)
        if (!copy.isFile) return false
        val digest = MessageDigest.getInstance("SHA-256")
        copy.inputStream().use { pump(it, digest, null) }
        return hex(digest) == sha256
    }

    /**
     * Deletes the copy or part [name], if there is one; a delete that fails throws. [forget] and [sweep] are how others
     * delete.
     */
    protected open fun drop(name: String) {
        Files.deleteIfExists(File(dir, name).toPath())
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

    /** Deletes [part] unless it was put in place; one whose delete fails is abandoned to [sweep]. */
    private fun endPart(part: File) = synchronized(lock) {
        part.delete()
        writing -= part.name
    }

    private fun isPart(name: String): Boolean = name.startsWith(PART_PREFIX) && name.endsWith(PART_SUFFIX)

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

    private fun syncDirectory() = FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val PART_PREFIX = "incoming-"
        const val PART_SUFFIX = ".part"
    }
}
