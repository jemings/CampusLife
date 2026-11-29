package campuslife.android.link

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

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
    syncDirectory(parentFile)
}

/** The move lasts a power cut only once the directory that names the file is on disk too. */
private fun syncDirectory(directory: File) {
    try {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    } catch (_: IOException) {
        // Some platforms refuse to open a directory; there the move is as lasting as the file system makes it.
    }
}
