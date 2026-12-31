package campuslife.owner

/**
 * The directory of an OLE compound file (.doc, .xls, .ppt, .hwp, and an encrypted Office document), read far enough to
 * name what its root holds. It takes a damaged file as the Hub's reader does (olefile): it goes on where it can, and a
 * table or a root it cannot read makes the file [NotReadable].
 */
internal class CompoundFile(private val file: FileBytes) {
    private val header = file.read(0, HEADER_BYTES).also { if (it.size < HEADER_BYTES) throw NotReadable("a header cut short") }
    private val sectorBytes = header.short(30).let { shift -> if (shift in 2..MAX_SHIFT) 1 shl shift else throw NotReadable("sectors of 2^$shift bytes") }
    private val sectorsInFile = (file.size + sectorBytes - 1) / sectorBytes - 1
    private val next = allocationTable()
    private val directory = chain(header.int(48))

    /** The names of the streams and storages in the root. */
    fun rootEntries(): List<String> {
        val entries = directory.size / ENTRY_BYTES
        if (entries == 0) throw NotReadable("no root entry")
        val used = BooleanArray(entries)
        val children = mutableListOf<Int>()
        walk(entryAt(0).child, children, used, depth = 0)
        return children.map(::entryAt).filter { it.type == STORAGE || it.type == STREAM }.map { it.name }
    }

    private class Entry(val name: String, val type: Int, val left: Long, val right: Long, val child: Long)

    private fun entryAt(index: Int): Entry {
        val at = index * ENTRY_BYTES
        val nameBytes = minOf(directory.short(at + 64), NAME_BYTES) - 2
        val name = String(directory, at, if (nameBytes < 0) NAME_BYTES + nameBytes else nameBytes, Charsets.UTF_16LE)
        return Entry(name, directory.unsigned(at + 66), directory.int(at + 68), directory.int(at + 72), directory.int(at + 76))
    }

    /** Adds the entry [index], and those left and right of it, to [siblings], and walks what is under each. An entry belongs to who names it first. */
    private fun walk(index: Long, siblings: MutableList<Int>, used: BooleanArray, depth: Int) {
        if (index >= used.size || used[index.toInt()]) return
        if (depth > MAX_DEPTH) throw NotReadable("a directory $MAX_DEPTH entries deep")
        used[index.toInt()] = true
        val entry = entryAt(index.toInt())
        walk(entry.left, siblings, used, depth + 1)
        siblings += index.toInt()
        walk(entry.right, siblings, used, depth + 1)
        walk(entry.child, mutableListOf(), used, depth + 1)
    }

    /** For each sector the one after it. Its own sectors are listed in the header, and in a chain of sectors when they are more than fit there. */
    private fun allocationTable(): LongArray {
        val table = mutableListOf<LongArray>()
        var entries = 0L
        fun add(sectors: LongArray) {
            for (each in sectors) {
                if (each == END_OF_CHAIN || each == FREE || entries >= sectorsInFile) return // what is past the file's sectors is cut off below
                table += sector(each).ints()
                entries += sectorBytes / 4
            }
        }
        add(header.copyOfRange(TABLE_LIST_AT, HEADER_BYTES).ints())
        val listed = header.int(72)
        if (listed != 0L) {
            val perSector = sectorBytes / 4 - 1
            val needed = Math.floorDiv(header.int(44) - TABLES_IN_HEADER + perSector - 1, perSector.toLong())
            var at = header.int(68)
            if (at >= sectorsInFile || listed != needed || needed > sectorsInFile) throw NotReadable("a damaged list of allocation tables")
            repeat(needed.toInt()) {
                val list = sector(at).ints()
                add(list.copyOf(perSector))
                at = list[perSector]
            }
            if (at != END_OF_CHAIN && at != FREE) throw NotReadable("a list of allocation tables without an end")
        }
        val whole = LongArray(table.sumOf { it.size })
        var at = 0
        for (part in table) {
            part.copyInto(whole, at)
            at += part.size
        }
        return if (whole.size > sectorsInFile) whole.copyOf(sectorsInFile.toInt()) else whole
    }

    private fun sector(index: Long): ByteArray =
        file.read((index + 1) * sectorBytes, sectorBytes).also { if (it.size < sectorBytes) throw NotReadable("a sector past the end") }

    /** The bytes of a chain of sectors, up to its end or to where it breaks; a chain that turns back on itself is read as long as a whole one could be. */
    private fun chain(first: Long): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        var at = first
        var read = 0
        while (read < next.size && at < next.size) {
            bytes.write(file.read((at + 1) * sectorBytes, sectorBytes))
            at = next[at.toInt()]
            read++
        }
        return bytes.toByteArray()
    }

    private companion object {
        const val HEADER_BYTES = 512
        const val TABLE_LIST_AT = 76
        const val TABLES_IN_HEADER = 109
        const val ENTRY_BYTES = 128
        const val NAME_BYTES = 64
        const val MAX_SHIFT = 20
        const val MAX_DEPTH = 900
        const val STORAGE = 1
        const val STREAM = 2
        const val END_OF_CHAIN = 0xFFFFFFFEL
        const val FREE = 0xFFFFFFFFL
    }
}

internal fun ByteArray.short(at: Int): Int = unsigned(at) or (unsigned(at + 1) shl 8)

internal fun ByteArray.int(at: Int): Long = short(at).toLong() or (short(at + 2).toLong() shl 16)

internal fun ByteArray.long(at: Int): Long = int(at) or (int(at + 4) shl 32)

private fun ByteArray.ints(): LongArray = LongArray(size / 4) { int(it * 4) }
