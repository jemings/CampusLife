package campuslife.android.record

import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Which file a recorder left unfinished may be deleted: only one that surely holds none of what it recorded. */
class Mp4Test {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `only a file without a byte of what was recorded is said to hold none`() {
        val none = mapOf(
            "nothing at all" to byteArrayOf(),
            "whose file it is" to FTYP,
            "the box of the sound, of a size not known yet" to FTYP + "????mdat".toByteArray(),
            "the same after room kept free" to FTYP + box("free", ByteArray(16)) + "????mdat".toByteArray(),
            "the box of the sound with a size of 64 bits" to FTYP + large("mdat", 16),
            "no box of sound among whole boxes" to FTYP + box("moov", ByteArray(4)),
        )
        val some = mapOf(
            "one byte of sound" to FTYP + "????mdat".toByteArray() + 1,
            "sound after room kept free" to FTYP + box("free", ByteArray(16)) + "????mdat".toByteArray() + 1,
            "sound in a box with a size of 64 bits" to FTYP + large("mdat", 0) + 1,
            "sound after another box with a size of 64 bits" to FTYP + large("free", 16) + box("mdat", byteArrayOf(1)),
            "a finished file" to FTYP + box("mdat", byteArrayOf(1, 2)) + box("moov", ByteArray(4)),
            "no MPEG-4 at all" to "OggS and more".toByteArray(),
            "fewer bytes than the head of a box" to byteArrayOf(0, 0, 0),
            "a box that says it is shorter than its head" to FTYP + ByteBuffer.allocate(8).putInt(4).put("free".toByteArray()).array(),
            "a box so long that no place is after it" to FTYP + large("free", Long.MAX_VALUE),
            "a box that goes on past the end" to ByteBuffer.allocate(8).putInt(100).put("free".toByteArray()).array(),
        )

        for ((what, bytes) in none) assertEquals(what, false, holds(bytes))
        for ((what, bytes) in some) assertEquals(what, true, holds(bytes))
    }

    /** It may hold all there is of the last minutes. */
    @Test
    fun `a file that cannot be read is not said to hold nothing`() {
        assertEquals(true, holdsRecorded(folder.newFolder("no file")))
        assertEquals(true, holdsRecorded(File(folder.root, "not there")))
    }

    private fun holds(bytes: ByteArray): Boolean = holdsRecorded(folder.newFile().apply { writeBytes(bytes) })

    private companion object {
        val FTYP = box("ftyp", "mp42".toByteArray())

        fun box(type: String, body: ByteArray): ByteArray =
            ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()

        /** The head of a box whose size, [size], stands in 64 bits. */
        fun large(type: String, size: Long): ByteArray = ByteBuffer.allocate(16).putInt(1).put(type.toByteArray()).putLong(size).array()
    }
}
