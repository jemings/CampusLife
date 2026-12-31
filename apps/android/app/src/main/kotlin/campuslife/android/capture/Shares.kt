package campuslife.android.capture

import campuslife.android.data.Captures
import campuslife.android.data.isTooLong
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Origin
import java.io.InputStream
import java.util.Locale

/**
 * What another app shared, or the user picked in the system file picker, made into one Capture (decision 14): text that
 * is a single URL is the Capture's url, any other text a text file of its UTF-8 bytes, never the note. Nothing shared
 * names a course, so every file is local only (D8).
 */
class Shares(private val captures: Captures) {
    /** One file: [open] gives its bytes; [filename] and [mime] are as the provider named them. */
    class Shared(val open: () -> InputStream, val filename: String?, val mime: String?)

    /** Returns the Capture made, or null when nothing came. */
    fun keep(origin: Origin, text: String?, files: List<Shared>): String? {
        val words = text?.takeIf { it.isNotBlank() }
        val url = words?.trim()?.takeIf { isUrl(it) && !isTooLong(it) }
        val incoming = files.map { Captures.Incoming(it.open, file(AttachmentRole.FILE, it.filename, mime(it.mime))) }
        val note = if (words != null && url == null) {
            val bytes = words.toByteArray(Charsets.UTF_8)
            listOf(Captures.Incoming({ bytes.inputStream() }, file(AttachmentRole.TEXT, null, TEXT_MIME)))
        } else {
            emptyList()
        }
        if (incoming.isEmpty() && note.isEmpty() && url == null) return null
        return captures.capture(origin, incoming + note, url = url)
    }

    private fun file(role: AttachmentRole, filename: String?, mime: String?) =
        Captures.NewFile(role, CloudPolicy.LOCAL_ONLY, filename = filename, declaredMime = mime)

    private companion object {
        const val TEXT_MIME = "text/plain"

        /** U+FEFF, which ECMAScript's \s, the contract's pattern language, counts as whitespace. */
        const val ZERO_WIDTH_NO_BREAK = 0xFEFF

        /** capture/commit_attachment's declared_mime, which has no parameters. */
        val MIME = Regex("[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*")

        /** capture/capture's url: http or https, and no whitespace or control character after it. */
        val URL_START = Regex("https?://")

        fun mime(declared: String?): String? = declared?.lowercase(Locale.ROOT)?.takeIf(MIME::matches)

        fun isUrl(text: String): Boolean {
            val start = URL_START.find(text)?.takeIf { it.range.first == 0 } ?: return false
            val rest = text.substring(start.range.last + 1)
            return rest.isNotEmpty() && rest.none { it.isWhitespace() || it.isISOControl() || it.code == ZERO_WIDTH_NO_BREAK || Character.isSpaceChar(it) }
        }
    }
}
