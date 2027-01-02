package campuslife.android.search

import android.util.Log
import campuslife.android.data.BlobFiles
import campuslife.android.data.isSha256
import java.io.IOException
import java.io.InputStream

/** How much of a text another app shared is searched, in bytes of its UTF-8; it opens whole. */
const val SHARED_BYTES = 64 * 1024

/** The words of the shared text [sha256] of [originals], as far as they are searched; null when there is no reading it. */
fun sharedWords(originals: BlobFiles, sha256: String): String? = if (!isSha256(sha256)) {
    null
} else {
    try {
        originals.file(sha256).inputStream().use(::beginningRead)
    } catch (failure: IOException) {
        Log.w(TAG, "the shared text $sha256 was not read", failure)
        null
    }
}

private fun beginningRead(from: InputStream): String {
    // One more than is taken tells whether the last character was cut.
    val bytes = ByteArray(SHARED_BYTES + 1)
    var read = 0
    while (read < bytes.size) {
        val more = from.read(bytes, read, bytes.size - read)
        if (more < 0) break
        read += more
    }
    var end = minOf(read, SHARED_BYTES)
    // The bytes of a character after its first are 10xxxxxx.
    while (end in 1 until read && bytes[end].toInt() and 0xC0 == 0x80) end--
    return String(bytes, 0, end, Charsets.UTF_8)
}

private const val TAG = "SharedWords"
