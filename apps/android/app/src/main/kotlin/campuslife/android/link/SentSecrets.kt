package campuslife.android.link

import java.io.File

/**
 * The pairing secrets this device sent, kept across restarts as SHA-256: the Hub revokes the Device a secret paired
 * when that secret comes again (D23), so none is sent twice.
 */
class SentSecrets(private val file: File) {
    /** Keeps [secret] as sent before it goes; false when it went before. */
    fun add(secret: String): Boolean = TODO()

    /** The Hub put [secret] off without judging it, so it may go again. */
    fun remove(secret: String): Unit = TODO()
}
