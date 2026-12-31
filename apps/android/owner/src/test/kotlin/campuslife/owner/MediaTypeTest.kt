package campuslife.owner

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is too large for a vector. */
class MediaTypeTest {
    private class Counted(private val bytes: ByteArray) : FileBytes {
        var read = 0L

        override val size: Long get() = bytes.size.toLong()

        override fun read(at: Long, count: Int): ByteArray =
            bytes.copyOfRange(minOf(at, size).toInt(), minOf(at + count, size).toInt()).also { read += it.size }
    }

    private fun zip(members: Int, content: ByteArray = ByteArray(0)): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            zip.setLevel(0)
            repeat(members) {
                zip.putNextEntry(ZipEntry("$it"))
                zip.write(content)
            }
        }
    }.toByteArray()

    @Test
    fun `an archive of ten thousand members is read, and one of more is refused`() {
        assertEquals("application/zip", mediaType(Counted(zip(10_000)), null, null))
        assertNull(mediaType(Counted(zip(10_001)), "과제.zip", "application/zip"))
    }

    /** A recording or an archive of gigabytes has its type told without being read into memory. */
    @Test
    fun `a large file is read at its ends alone`() {
        val file = Counted(zip(1, ByteArray(8 * 1024 * 1024)))

        assertEquals("application/zip", mediaType(file, null, null))
        assertTrue("${file.read} bytes read", file.read < 256 * 1024)
    }
}
