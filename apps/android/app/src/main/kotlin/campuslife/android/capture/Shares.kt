package campuslife.android.capture

import campuslife.android.data.CaptureOutbox
import campuslife.wire.Origin
import java.io.InputStream

/** What another app shared, or the user picked with the system file picker, made into one Capture (decision 14). */
class Shares(private val captures: CaptureOutbox) {
    /** One file: [open] gives its bytes; [filename] and [mime] are as the provider named them. */
    class Shared(val open: () -> InputStream, val filename: String?, val mime: String?)

    /** Returns the Capture made, or null when nothing came. */
    fun keep(origin: Origin, text: String?, files: List<Shared>): String? = TODO("#3 PR8")
}
