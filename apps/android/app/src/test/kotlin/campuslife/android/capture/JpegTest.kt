package campuslife.android.capture

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Only a file that surely holds no picture is deleted: the original may have been written nowhere else. */
class JpegTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun surelyNone(bytes: ByteArray): Boolean = endsBeforePicture(File(folder.root, "a.jpg").apply { writeBytes(bytes) })

    /** The marker may have any number of fill bytes before it (ITU T.81, B.1.1.2). */
    @Test
    fun `a JPEG cut before its picture data surely holds none, and one cut later may`() {
        for (fill in 0..3) {
            val heads = bytes(0xFF, 0xD8) + segment(0xE1, "Exif".toByteArray() + A_JPEG, fill) + segment(0xDB, ByteArray(65), fill) + segment(0xDA, ByteArray(10), fill)
            val whole = heads + bytes(0x12, 0xFF, 0x00, 0x34, 0xFF, 0xD0, 0x56, 0xFF, 0xD9)
            for (length in 0..whole.size) {
                assertEquals("$length of ${whole.size} bytes, $fill fill bytes", length <= heads.size, surelyNone(whole.copyOf(length)))
            }
        }
    }

    @Test
    fun `a file built in a way this does not know may hold a picture`() {
        val head = bytes(0xFF, 0xD8) + segment(0xDB, bytes(1, 2))
        val odd = mapOf(
            "no marker where one is due" to head + bytes(0x00, 0x11, 0x22, 0x33),
            "a length shorter than itself" to head + bytes(0xFF, 0xE1, 0, 1, 0x55),
            "a marker with no length" to head + bytes(0xFF, 0x01, 0xFF, 0xE1, 0, 9),
            "an end with no picture" to head + bytes(0xFF, 0xD9),
            "no JPEG" to ByteArray(100),
            "a start that is none" to bytes(0xFF, 0x00),
        )
        for ((what, bytes) in odd) assertFalse(what, surelyNone(bytes))
    }

    @Test
    fun `a file that cannot be read now may hold a picture`() {
        assertFalse(endsBeforePicture(folder.newFolder("a folder in its place")))
        assertTrue(endsBeforePicture(folder.newFile("empty")))
    }

    companion object {
        /** A JPEG as a camera writes one, with a small one of its own in the EXIF data, which ends before it does. */
        val A_JPEG = jpeg()
        val JPEG = jpeg(segment(0xE1, "Exif".toByteArray() + A_JPEG), segment(0xDB, ByteArray(65)))

        private fun jpeg(vararg heads: ByteArray): ByteArray = bytes(0xFF, 0xD8) + heads.fold(byteArrayOf()) { all, head -> all + head } +
            segment(0xDA, ByteArray(10)) + bytes(0x12, 0xFF, 0x00, 0x34, 0xFF, 0xD0, 0x56) + bytes(0xFF, 0xD9)

        private fun segment(marker: Int, body: ByteArray, fill: Int = 0): ByteArray =
            ByteArray(fill) { 0xFF.toByte() } + bytes(0xFF, marker, 0, body.size + 2) + body

        private fun bytes(vararg each: Int): ByteArray = ByteArray(each.size) { each[it].toByte() }
    }
}
