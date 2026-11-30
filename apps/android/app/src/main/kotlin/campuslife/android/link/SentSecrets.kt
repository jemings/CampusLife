package campuslife.android.link

import java.io.File
import java.security.MessageDigest

/**
 * The pairing secrets this device sent, kept across restarts as SHA-256: the Hub revokes the Device a secret paired
 * when that secret comes again (D23), so none is sent twice.
 */
class SentSecrets(private val file: File) {
    private var kept: MutableSet<String>? = null

    /** Keeps [secret] as sent before it goes; false when it went before. Throws IOException when it cannot be kept. */
    @Synchronized
    fun add(secret: String): Boolean {
        val digests = digests()
        val digest = digestOf(secret)
        if (digest in digests) return false
        save(digests + digest)
        digests += digest
        return true
    }

    /** The Hub put [secret] off without judging it, so it may go again. */
    @Synchronized
    fun remove(secret: String) {
        val digests = digests()
        if (digests.remove(digestOf(secret))) save(digests)
    }

    private fun digests(): MutableSet<String> =
        kept ?: (if (file.exists()) file.readLines().filter { it.isNotEmpty() }.toMutableSet() else mutableSetOf()).also { kept = it }

    private fun save(digests: Set<String>) = file.rewrite { out -> out.write(digests.joinToString("") { "$it\n" }.toByteArray()) }

    private fun digestOf(secret: String): String =
        MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()).joinToString("") { "%02x".format(it) }
}
