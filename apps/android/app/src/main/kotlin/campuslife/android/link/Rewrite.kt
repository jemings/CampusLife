package campuslife.android.link

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Writes this file whole: [write] fills a next file that is moved over this one, so a write cut short keeps what was. */
internal fun File.rewrite(write: (OutputStream) -> Unit) {
    val next = File(parentFile, "$name.next")
    var moved = false
    try {
        FileOutputStream(next).use { out ->
            write(out)
            out.fd.sync()
        }
        Files.move(next.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        moved = true
    } finally {
        if (!moved) next.delete()
    }
}
