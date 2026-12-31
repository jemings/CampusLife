package campuslife.android.capture

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Whether [file], which a camera may not have finished, surely holds no picture: it is empty, or a JPEG that ends before its picture
 * data. One built in any way this does not know may hold a picture, and so may one that cannot be read now.
 */
internal fun endsBeforePicture(file: File): Boolean = try {
    BufferedInputStream(file.inputStream()).use(::endsBeforePicture)
} catch (_: IOException) {
    false
}

private fun endsBeforePicture(from: InputStream): Boolean {
    for (expected in listOf(MARK, START)) {
        val byte = from.read()
        if (byte < 0) return true
        if (byte != expected) return false
    }
    while (true) {
        val mark = from.read()
        if (mark < 0) return true
        if (mark != MARK) return false
        var type = from.read()
        // Any number of fill bytes may stand before a marker (ITU T.81, B.1.1.2).
        while (type == MARK) type = from.read()
        if (type < 0) return true
        if (type !in WITH_LENGTH) return false
        val high = from.read()
        val low = from.read()
        if (low < 0) return true
        // The length counts its own two bytes.
        val body = (high shl 8) + low - 2
        if (body < 0) return false
        repeat(body) { if (from.read() < 0) return true }
        if (type == PICTURE) return from.read() < 0
    }
}

private const val MARK = 0xFF
private const val START = 0xD8

/** The marker of the segment the picture data follows. */
private const val PICTURE = 0xDA

/** The markers a segment begins with: the frames and tables from 0xC0, but for the restarts, starts and ends from 0xD0 to 0xD9. */
private val WITH_LENGTH = (0xC0..0xFE) - (0xD0..0xD9)
