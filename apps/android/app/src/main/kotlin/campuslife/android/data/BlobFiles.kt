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
            for (part in parts) part.file.delete()
        }
    }

    /**
     * Runs [unname], which removes every row that names the copies it returns, then deletes those copies, while no
     * [put] runs (#136). A copy whose delete fails is left, and the others still go.
     */
    fun forget(unname: () -> Set<String>): Forgotten = synchronized(lock) {
        val copies = unname()
        val left = mutableMapOf<String, IOException>()
        for (sha256 in copies) {
            try {
                drop(sha256)
            } catch (failure: IOException) {
                left[sha256] = failure
            }
        }
        Forgotten(copies, left)
    }

    /** Whether the copy of [sha256] is here and still holds those bytes; a read that fails throws instead. */
    fun verify(sha256: String): Boolean {
        val copy = file(sha256)
        if (!copy.isFile) return false
        val digest = MessageDigest.getInstance("SHA-256")
        copy.inputStream().use { pump(it, digest, null) }
        return hex(digest) == sha256
    }

    /** Deletes the copy of [sha256], if there is one; a delete that fails throws. [forget] is how others delete. */
    protected open fun drop(sha256: String) {
        Files.deleteIfExists(file(sha256).toPath())
    }

    private fun copyIn(source: InputStream): Part {
        dir.mkdirs()
        val part = File.createTempFile("incoming-", ".part", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val size = FileOutputStream(part).use { out -> pump(source, digest, out).also { out.fd.sync() } }
            return Part(part, Kept(hex(digest), size))
        } catch (failure: Throwable) {
            part.delete()
            throw failure
        }
    }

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
    }
}
