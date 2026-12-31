package campuslife.android.record

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Whether [file], an MPEG-4 file a recorder may not have finished, holds any of what it recorded: a byte in its mdat box, whose
 * size is written only at the end. A file that is not built as one, or cannot be read, is said to hold some.
 */
internal fun holdsRecorded(file: File): Boolean = try {
    RandomAccessFile(file, "r").use(::holdsRecorded)
} catch (_: IOException) {
    true
}

private fun holdsRecorded(from: RandomAccessFile): Boolean {
    val length = from.length()
    var at = 0L
    while (at < length) {
        from.seek(at)
        val size = from.readInt().toLong() and 0xffffffffL
        val type = from.readInt()
        val large = if (size == LARGE) from.readLong() else null
        if (type == MDAT) return length > from.filePointer
        val whole = large ?: size
        if (whole < HEADER) return true
        at += whole
    }
    return at != length
}

private const val HEADER = 8L

/** A size of 1 says that the box has a 64-bit one after its type. */
private const val LARGE = 1L

/** "mdat". */
private const val MDAT = 0x6d646174
