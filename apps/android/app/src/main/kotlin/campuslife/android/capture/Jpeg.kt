package campuslife.android.capture

import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream

/** What a file a camera may not have finished holds: a picture from its start to its end, only its beginning, or neither. */
internal enum class Jpeg { WHOLE, CUT, OTHER }

/**
 * Reads [file] as a JPEG: the marker of its start, the segments before the picture by their lengths, as one of them may hold a
 * small JPEG with an end of its own, and then the picture up to the marker of its end, which cannot stand within it. A file that
 * runs out on the way was cut there, and one built in any other way is not said to be a picture or a part of one.
 */
internal fun jpegOf(file: File): Jpeg = BufferedInputStream(file.inputStream()).use(::read)

private fun read(from: InputStream): Jpeg {
    for (expected in listOf(MARK, START)) {
        val byte = from.read()
        if (byte < 0) return Jpeg.CUT
        if (byte != expected) return Jpeg.OTHER
    }
    while (true) {
        val mark = from.read()
        if (mark < 0) return Jpeg.CUT
        if (mark != MARK) return Jpeg.OTHER
        val type = from.read()
        val high = from.read()
        val low = from.read()
        if (low < 0) return Jpeg.CUT
        val body = (high shl 8) + low - LENGTH_BYTES
        if (body < 0) return Jpeg.OTHER
        repeat(body) { if (from.read() < 0) return Jpeg.CUT }
        if (type == PICTURE) return if (reachesEnd(from)) Jpeg.WHOLE else Jpeg.CUT
    }
}

private fun reachesEnd(from: InputStream): Boolean {
    var before = 0
    while (true) {
        val byte = from.read()
        if (byte < 0) return false
        if (before == MARK && byte == END) return true
        before = byte
    }
}

private const val MARK = 0xFF
private const val START = 0xD8
private const val PICTURE = 0xDA
private const val END = 0xD9

/** A segment's length counts its own two bytes. */
private const val LENGTH_BYTES = 2
