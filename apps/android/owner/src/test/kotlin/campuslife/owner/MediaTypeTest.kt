package campuslife.owner

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is too large for a vector, and that no file makes it throw. */
class MediaTypeTest {
    private class Counted(private val bytes: ByteArray) : FileBytes {
        var read = 0L

        override val size: Long get() = bytes.size.toLong()

        override fun read(at: Long, count: Int): ByteArray {
            require(at >= 0 && count > 0 && at + count <= size) { "$count bytes at $at of a file of $size" }
            return bytes.copyOfRange(at.toInt(), at.toInt() + count).also { read += it.size }
        }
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

    /** Whatever [mediaType] calls a text is read as the text it is. */
    @Test
    fun `a text is read in the encoding it was found to be one in`() {
        val words = "트리의 순회 abc"
        // 트리의 순회, as CP949 writes it.
        val cp949 = "c6aeb8aec0c720bcf8c8b820616263".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val written = listOf(
            words.toByteArray(),
            byteArrayOf(-17, -69, -65) + words.toByteArray(),
            byteArrayOf(-1, -2) + words.toByteArray(Charsets.UTF_16LE),
            byteArrayOf(-2, -1) + words.toByteArray(Charsets.UTF_16BE),
            cp949,
        )
        for (bytes in written) {
            assertEquals("text/plain", mediaType(Counted(bytes), null, null))
            assertEquals(words, textOf(bytes))
        }
        assertEquals("a letter cut off is left out", "트", textOf("트리".toByteArray().copyOf(5)))
        assertEquals("", textOf(ByteArray(0)))
    }

    /** A recording or an archive of gigabytes has its type told without being read into memory. */
    @Test
    fun `a large file is read at its ends alone`() {
        val file = Counted(zip(1, ByteArray(8 * 1024 * 1024)))

        assertEquals("application/zip", mediaType(file, null, null))
        assertTrue("${file.read} bytes read", file.read < 256 * 1024)
    }

    /**
     * A .doc whose streams each hang from the one before, so that the tree is as deep as it has [streams]. Its directory of
     * [directorySectors] is one chain that ends, or for [turnsBack] begins again.
     */
    private fun document(shift: Int, streams: Int, directorySectors: Int, paddingSectors: Int = 0, turnsBack: Boolean = false): ByteArray {
        val sector = 1 shl shift
        val perTable = sector / 4
        val used = directorySectors + paddingSectors
        val tables = generateSequence(1) { it + 1 }.first { it * perTable >= used + it }
        val file = ByteBuffer.allocate((1 + used + tables) * sector).order(ByteOrder.LITTLE_ENDIAN)
        for ((at, byte) in intArrayOf(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1).withIndex()) file.put(at, byte.toByte())
        file.putShort(24, 0x3E).putShort(26, 3).putShort(28, 0xFFFE.toShort()).putShort(30, shift.toShort()).putShort(32, 6)
        file.putInt(44, tables).putInt(48, 0).putInt(56, 4096).putInt(60, -2).putInt(68, -2)
        for (each in 0 until 109) file.putInt(76 + each * 4, if (each < tables) used + each else -1)
        for (entry in 0..streams) {
            val at = sector + entry * 128
            val name = when (entry) {
                0 -> "Root Entry"
                streams -> "WordDocument"
                else -> "s$entry"
            }
            file.position(at)
            file.put(name.toByteArray(Charsets.UTF_16LE))
            file.putShort(at + 64, (name.length * 2 + 2).toShort()).put(at + 66, if (entry == 0) 5 else 2)
            file.putInt(at + 68, if (entry in 1 until streams) entry + 1 else -1).putInt(at + 72, -1).putInt(at + 76, if (entry == 0) 1 else -1)
        }
        for (each in 0 until tables * perTable) {
            val next = when {
                each < directorySectors - 1 -> each + 1
                each == directorySectors - 1 -> if (turnsBack) 0 else -2
                else -> -1
            }
            file.putInt((1 + used) * sector + each * 4, next)
        }
        return file.array()
    }

    @Test
    fun `a directory that turns back on itself is read no further than the limit`() {
        val file = Counted(document(shift = 12, streams = 1, directorySectors = 2, paddingSectors = 8000, turnsBack = true))

        assertNull(mediaType(file, "보고서.doc", "application/msword"))
        assertTrue("${file.read} bytes read of ${file.size}", file.read < 5 * 1024 * 1024)
    }

    @Test
    fun `a directory of thousands of entries is read, and one past the limit is refused`() {
        assertEquals("application/msword", mediaType(Counted(document(shift = 12, streams = 1, directorySectors = 1024)), null, null))
        assertNull(mediaType(Counted(document(shift = 12, streams = 1, directorySectors = 1025)), null, null))
    }

    /** A chain that turns back within the sectors of a small file ends where a whole one would, and the file is what it is. */
    @Test
    fun `a small file whose directory turns back on itself has its type`() {
        assertEquals("application/msword", mediaType(Counted(document(shift = 9, streams = 1, directorySectors = 1, paddingSectors = 20, turnsBack = true)), null, null))
    }

    @Test
    fun `a tree is walked however deep it is`() {
        assertEquals("application/msword", mediaType(Counted(document(shift = 12, streams = 32_767, directorySectors = 1024)), null, null))
    }

    @Test
    fun `sectors of a size no file has are refused`() {
        val whole = document(shift = 9, streams = 1, directorySectors = 1)
        for (shift in listOf(0, 1, 21, 31, 32, 63, 64, 0xFFFF)) {
            val file = whole.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(30, shift.toShort()) }
            assertNull("2^$shift", mediaType(Counted(file), null, null))
        }
    }

    /** A file of 1.2 GB of zeros after its header, of which nothing is in memory: it has [lists] sectors of tables, each of them the first one. */
    private class Vast(shift: Int, tables: Long, lists: Int) : FileBytes {
        private val header = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN).also { header ->
            for ((at, byte) in intArrayOf(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1).withIndex()) header.put(at, byte.toByte())
            header.putShort(30, shift.toShort()).putShort(32, 6).putInt(44, tables.toInt()).putInt(68, 0).putInt(72, lists).putInt(76, -1)
        }.array()
        var read = 0L

        override val size = 1_200L * 1024 * 1024

        override fun read(at: Long, count: Int): ByteArray =
            ByteArray(count).also { if (at == 0L) header.copyInto(it, endIndex = minOf(it.size, 512)) }.also { read += it.size }
    }

    @Test
    fun `more lists of tables than any file needs are refused before they are read`() {
        val lists = 1025
        val file = Vast(shift = 9, tables = 109 + lists * 127L, lists = lists)

        assertNull(mediaType(file, "보고서.doc", null))
        assertTrue("${file.read} bytes read", file.read < 256 * 1024)
    }

    /** Each list here names 262,143 tables. */
    @Test
    fun `tables past those a file has sectors for are not kept`() {
        val lists = 1024
        assertNull(mediaType(Vast(shift = 20, tables = 109 + lists * 262_143L, lists = lists), "보고서.doc", null))
    }

    /** An archive that lists one empty member, and holds no more of it than the start. */
    private fun listing(name: ByteArray, extra: ByteArray = ByteArray(0)): ByteArray {
        val entry = ByteBuffer.allocate(4 + 46 + name.size + extra.size + 22).order(ByteOrder.LITTLE_ENDIAN)
        entry.putInt(0x04034B50).putInt(0x02014B50).putShort(20).putShort(20).putShort(0x800).putShort(0).putInt(0).putInt(0).putInt(0).putInt(0)
        entry.putShort(name.size.toShort()).putShort(extra.size.toShort()).putShort(0).putShort(0).putShort(0).putInt(0).putInt(0).put(name).put(extra)
        entry.putInt(0x06054B50).putShort(0).putShort(0).putShort(1).putShort(1).putInt(46 + name.size + extra.size).putInt(4).putShort(0)
        return entry.array()
    }

    @Test
    fun `a member with a name longer than any path is refused`() {
        assertEquals("application/zip", mediaType(Counted(listing(ByteArray(2048) { 'a'.code.toByte() })), null, null))
        assertNull(mediaType(Counted(listing(ByteArray(2049) { 'a'.code.toByte() })), null, null))
    }

    @Test
    fun `a longer name in the extra field is refused too`() {
        fun named(count: Int): ByteArray {
            val field = ByteBuffer.allocate(9 + count).order(ByteOrder.LITTLE_ENDIAN).putShort(0x7075).putShort((5 + count).toShort()).put(1)
            return field.putInt(CRC32().apply { update('a'.code) }.value.toInt()).put(ByteArray(count) { 'b'.code.toByte() }).array()
        }

        assertEquals("application/zip", mediaType(Counted(listing(byteArrayOf('a'.code.toByte()), named(2048))), null, null))
        assertNull(mediaType(Counted(listing(byteArrayOf('a'.code.toByte()), named(2049))), null, null))
    }

    /** No vector: the Hub refuses it since its Python looks at where the record is said to be. That of 3.12.10 takes it for a ZIP. */
    @Test
    fun `the end record of a large archive has to be where its list ends`() {
        fun large(listAt: Long, recordAt: Long): ByteArray {
            val list = 46 + 1L
            val file = ByteBuffer.allocate(4 + list.toInt() + 56 + 20 + 22).order(ByteOrder.LITTLE_ENDIAN)
            file.putInt(0x04034B50).putInt(0x02014B50).putShort(20).putShort(20).position(4 + 28)
            file.putShort(1).position(4 + 46)
            file.put('a'.code.toByte()).putInt(0x06064B50).putLong(44).putShort(45).putShort(45).putInt(0).putInt(0)
            file.putLong(1).putLong(1).putLong(list).putLong(listAt).putInt(0x07064B50).putInt(0).putLong(recordAt).putInt(1)
            return file.putInt(0x06054B50).putInt(0).putInt(-1).putLong(-1).putShort(0).array()
        }

        assertEquals("application/zip", mediaType(Counted(large(listAt = 4, recordAt = 51)), null, null))
        assertNull(mediaType(Counted(large(listAt = 5, recordAt = 51)), null, null))
        assertNull(mediaType(Counted(large(listAt = -10, recordAt = 37)), null, null))
    }

    @Test
    fun `a mimetype that says to be millions of bytes long is read at its start`() {
        val name = "mimetype".toByteArray()
        val content = 8 * 1024 * 1024
        val file = ByteBuffer.allocate(30 + name.size + content + 46 + name.size + 22).order(ByteOrder.LITTLE_ENDIAN)
        file.putInt(0x04034B50).position(26)
        file.putShort(name.size.toShort()).putShort(0).put(name).position(30 + name.size + content)
        val list = file.position()
        file.putInt(0x02014B50).putShort(20).putShort(20).putShort(0).putShort(8).putInt(0).putInt(0).putInt(content).putInt(100)
        file.putShort(name.size.toShort()).position(list + 46)
        file.put(name).putInt(0x06054B50).putInt(0).putShort(1).putShort(1).putInt(46 + name.size).putInt(list).putShort(0)
        val counted = Counted(file.array())

        assertEquals("application/zip", mediaType(counted, null, null))
        assertTrue("${counted.read} bytes read", counted.read < 256 * 1024)
    }

    @Test
    fun `a list of members longer than any honest one is refused before it is read`() {
        val list = 5 * 1024 * 1024
        val end = ByteBuffer.allocate(list + 22).order(ByteOrder.LITTLE_ENDIAN)
        end.putInt(0, 0x04034B50).putInt(list, 0x06054B50).putInt(list + 12, list)
        val file = Counted(end.array())

        assertNull(mediaType(file, null, null))
        assertTrue("${file.read} bytes read", file.read < 256 * 1024)
    }

    /** Every number of a header is made each kind of wrong, one at a time and some together: the answer is a type or none, never a throw. */
    @Test
    fun `no damaged header makes it throw`() {
        val root = File(checkNotNull(System.getProperty("campuslife.owner.vectors")) { "the build sets campuslife.owner.vectors" })
        val files = OwnerVector.files(root).filter { it.operation == "media_type" }.map { it.name to it.bytes }
            .filter { (_, bytes) -> bytes.size in 22..MAX_DAMAGED && (bytes.startsWith("PK") || bytes[0] == 0xD0.toByte()) }
        assertTrue("${files.size} files", files.size > 30)
        val thrown = sortedMapOf<String, String>()
        fun ask(name: String, bytes: ByteArray) {
            runCatching { mediaType(Counted(bytes), null, null) }.onFailure { thrown.putIfAbsent(it.toString(), name) }
        }

        for ((name, bytes) in files) {
            val places = if (bytes.startsWith("PK")) bytes.indices.toList().takeLast(HEADER) else (0 until minOf(HEADER, bytes.size)).toList()
            for (at in places) {
                for (value in DAMAGE) ask("$name, $value at $at", bytes.copyOf().also { it[at] = value.toByte() })
                for (width in listOf(2, 4, 8)) {
                    for (value in listOf(0, 0x7F, 0x80, 0xFF)) {
                        ask("$name, $width of $value at $at", bytes.copyOf().also { it.fill(value.toByte(), at, minOf(at + width, it.size)) })
                    }
                }
            }
            val random = Random(name.hashCode().toLong())
            repeat(500) { number ->
                val damaged = bytes.copyOf()
                repeat(2 + random.nextInt(5)) { damaged[places[random.nextInt(places.size)]] = DAMAGE[random.nextInt(DAMAGE.size)].toByte() }
                ask("$name, damage $number", damaged)
            }
        }

        assertEquals(emptyMap<String, String>(), thrown)
    }

    private companion object {
        const val HEADER = 512
        const val MAX_DAMAGED = 64 * 1024
        val DAMAGE = listOf(0, 1, 2, 9, 0x14, 0x7F, 0x80, 0xFE, 0xFF)
    }
}
