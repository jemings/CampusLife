package campuslife.owner

import java.io.ByteArrayOutputStream

/**
 * The directory of an OLE compound file (.doc, .xls, .ppt, .hwp, and an encrypted Office document), read far enough to
 * name what its root holds. It takes a damaged file as the Hub's reader does (olefile): it goes on where it can, and a
 * table or a root it cannot read makes the file [NotReadable].
 *
 * A header may say anything, so each number of it that a size or a count is made of is held to a range first: sectors of 2^2 to
 * 2^[MAX_SHIFT] bytes (real ones are 2^9 or 2^12), small ones of at most 2^[MAX_MINI_SHIFT], at most [MAX_LISTS] sectors that
 * list the tables, and a directory of at most [MAX_DIRECTORY_BYTES]. The tables are never in memory whole.
 */
internal class CompoundFile(private val file: FileBytes) {
    private val header = file.read(0, HEADER_BYTES).also { if (it.size < HEADER_BYTES) throw NotReadable("a header cut short") }
    private val sectorBytes = header.short(30).let { shift -> if (shift in MIN_SHIFT..MAX_SHIFT) 1 shl shift else throw NotReadable("sectors of 2^$shift bytes") }
    private val sectorsInFile = (file.size + sectorBytes - 1) / sectorBytes - 1
    private val sectorsInTable = sectorBytes / NUMBER_BYTES
    private val tables = tableSectors()

    /** The sectors the tables say something of. */
    private val sectors = minOf(tables.size.toLong() * sectorsInTable, sectorsInFile)
    private var tableRead = -1L
    private var table = ByteArray(0)
    private val directory: ByteArray

    init {
        val miniShift = header.short(32)
        if (miniShift > MAX_MINI_SHIFT) throw NotReadable("small sectors of 2^$miniShift bytes")
        directory = chain(header.int(48))
    }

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

    /**
     * Where the allocation tables are, which say for each sector the one after it. The header lists the first ones, and a chain
     * of sectors those that do not fit there. All of them have to be in the file; those past what its sectors need are not kept.
     */
    private fun tableSectors(): List<Long> {
        val needed = sectorsInFile / sectorsInTable + 1
        val tables = mutableListOf<Long>()
        fun add(listed: LongArray) {
            for (sector in listed) {
                if (sector == END_OF_CHAIN || sector == FREE) return
                if ((sector + 2) * sectorBytes > file.size) throw NotReadable("an allocation table past the end")
                if (tables.size < needed) tables += sector
            }
        }
        add(header.copyOfRange(TABLE_LIST_AT, HEADER_BYTES).numbers())
        val lists = header.int(72)
        if (lists == 0L) return tables
        val inList = sectorsInTable - 1 // the last number of a list is the sector of the next list
        if (inList == 0 || lists > minOf(MAX_LISTS, sectorsInFile)) throw NotReadable("$lists lists of allocation tables")
        var at = header.int(68)
        if (at >= sectorsInFile || lists != Math.floorDiv(header.int(44) - TABLES_IN_HEADER + inList - 1, inList.toLong())) {
            throw NotReadable("a damaged list of allocation tables")
        }
        repeat(lists.toInt()) {
            val list = sector(at).numbers()
            add(list.copyOf(inList))
            at = list[inList]
        }
        if (at != END_OF_CHAIN && at != FREE) throw NotReadable("a list of allocation tables without an end")
        return tables
    }

    private fun sector(index: Long): ByteArray =
        file.read((index + 1) * sectorBytes, sectorBytes).also { if (it.size < sectorBytes) throw NotReadable("a sector past the end") }

    private fun after(sector: Long): Long {
        val at = tables[(sector / sectorsInTable).toInt()]
        if (at != tableRead) {
            table = sector(at)
            tableRead = at
        }
        return table.int((sector % sectorsInTable).toInt() * NUMBER_BYTES)
    }

    /**
     * The bytes of a chain of sectors, up to its end or to where it breaks. One that turns back on itself is read as long as a
     * whole one could be, but no further than [MAX_DIRECTORY_BYTES].
     */
    private fun chain(first: Long): ByteArray {
        val bytes = ByteArrayOutputStream()
        var at = first
        var read = 0L
        while (read < sectors && at < sectors) {
            if (bytes.size() + sectorBytes > MAX_DIRECTORY_BYTES) throw NotReadable("a directory of more than $MAX_DIRECTORY_BYTES bytes")
            bytes.write(file.read((at + 1) * sectorBytes, sectorBytes))
            at = after(at)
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
        const val NUMBER_BYTES = 4
        const val MIN_SHIFT = 2
        const val MAX_SHIFT = 20

        /** The Hub's reader writes the size out for its log, and Python writes no number of more than 4300 digits. */
        const val MAX_MINI_SHIFT = 14_284

        /** With sectors of 512 bytes this many lists are enough for a file of 8 GiB. */
        const val MAX_LISTS = 1024L

        /**
         * 32,768 entries. A document has a handful, and a few more for each object embedded in it; only a damaged or a made file
         * has a longer directory, mostly one whose chain turns back on itself.
         */
        const val MAX_DIRECTORY_BYTES = 4 * 1024 * 1024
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

private fun ByteArray.numbers(): LongArray = LongArray(size / 4) { int(it * 4) }
