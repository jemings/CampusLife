package campuslife.android.data

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Writes [text] to [file] whole or not at all, and on disk before it returns, as [BlobFiles] does: a process or a device that
 * dies mid-write leaves the one before.
 */
internal fun writeWhole(file: File, text: String) {
    val partial = File(file.parentFile, "${file.name}.partial")
    FileOutputStream(partial).use {
        it.write(text.toByteArray(Charsets.UTF_8))
        it.fd.sync()
    }
    check(partial.renameTo(file)) { "cannot replace $file" }
    syncDirectory(file.parentFile!!)
}

/** Has what was named, renamed or deleted in [dir] on disk. */
internal fun syncDirectory(dir: File) = FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
