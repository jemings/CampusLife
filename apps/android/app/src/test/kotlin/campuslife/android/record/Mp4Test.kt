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

    @Test
    fun `an MPEG-4 file is a sound when a track is one and none is a picture`() {
        val tracks = box("moov", box("mvhd", ByteArray(100)), track("soun"))
        val sounds = mapOf(
            "as MediaRecorder leaves one" to mpeg4("soun"),
            "with words and chapters beside it" to mpeg4("text", "soun", "sbtl", "meta"),
            "its tracks first, and cut in what was recorded" to FTYP + tracks + "\u0000\u0000\u0001\u0000mdat".toByteArray() + 1,
            "recorded into a box with a size of 64 bits" to FTYP + large("mdat", 20) + ByteArray(4) + tracks,
            "with a last box that goes on to the end" to FTYP + ByteArray(4) + tracks.drop(4).toByteArray(),
        )
        val none = mapOf(
            "a film" to mpeg4("vide", "soun"),
            "a film without a sound" to mpeg4("vide"),
            "no track" to mpeg4(),
            "nothing at all" to byteArrayOf(),
            "left before its tracks were written" to unfinished(),
            "cut within its tracks" to mpeg4("soun").run { copyOf(size - 40) },
            "a box that says it is shorter than its head" to FTYP + ByteBuffer.allocate(8).putInt(4).put("moov".toByteArray()).array(),
            "a box shorter than its head, and tracks where it says it ends" to FTYP + ByteArray(3) + 4 + tracks,
            "a track that goes on past the box it is in" to FTYP + ByteBuffer.allocate(4).putInt(16).array() + "moov".toByteArray() + track("soun"),
            "a box so long that no place is after it" to FTYP + large("free", Long.MAX_VALUE) + tracks,
            "a kind of track cut short, and its letters after it" to FTYP + box("moov", box("trak", box("mdia", box("hdlr", ByteArray(8)), "soun".toByteArray()))),
            "a track that does not say its kind" to FTYP + box("moov", box("trak", box("tkhd", ByteArray(84)), box("mdia", box("minf"))), track("soun")),
            "a track with nothing in it" to FTYP + box("moov", track("soun"), box("trak")),
            "a track whose kind is cut short" to FTYP + box("moov", box("trak", box("mdia", box("hdlr", ByteArray(8)))), track("soun")),
            "a track of a kind not known here" to mpeg4("soun", "abcd"),
            "still pictures, as a cover" to mpeg4("soun", "pict"),
            "no MPEG-4 at all" to "OggS and more".toByteArray(),
        )

        for ((what, bytes) in sounds) assertEquals(what, true, sound(bytes))
        for ((what, bytes) in none) assertEquals(what, false, sound(bytes))
        assertEquals(false, isSoundAlone(File(folder.root, "not there")))
    }

    /** As many boxes as fit in the largest original would keep the list of them waiting; what stands after so many is not found. */
    @Test
    fun `a file of nothing but boxes is not read to its end`() {
        val empty = box("free")
        val many = ByteArray(empty.size * 10_000) { empty[it % empty.size] }

        for (bytes in listOf(FTYP + many + mpeg4("soun"), FTYP + box("moov", many, track("soun")))) assertEquals(false, sound(bytes))
    }

    private fun sound(bytes: ByteArray): Boolean = isSoundAlone(folder.newFile().apply { writeBytes(bytes) })

    private fun holds(bytes: ByteArray): Boolean = holdsRecorded(folder.newFile().apply { writeBytes(bytes) })

    private companion object {
        val FTYP = box("ftyp", "mp42".toByteArray())

        /** The head of a box whose size, [size], stands in 64 bits. */
        fun large(type: String, size: Long): ByteArray = ByteBuffer.allocate(16).putInt(1).put(type.toByteArray()).putLong(size).array()
    }
}
