package campuslife.owner

import java.text.Normalizer
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * What a ZIP lists: the names of its members, checked as the Hub checks them (extract/safe_zip.py) before a file is
 * opened. A name that leaves the archive, is empty, a link, encrypted, or listed twice makes the file [NotReadable], as
 * does a list that cannot be read. The platform's ZipFile takes some of these and wants a file on disk.
 */
internal class ZipNames private constructor(private val file: FileBytes, private val members: List<Member>, private val directoryAt: Long) {
    class Member(
        val name: String,
        /** The name as the list spells it, before a Unicode name in the extra fields took its place. */
        val listedName: String,
        val flags: Int,
        val method: Int,
        val crc: Long,
        val compressedSize: Long,
        val size: Long,
        val headerAt: Long,
    )

    /** The last member of the name, which is the one a reader finds. */
    fun last(name: String): Member? = members.lastOrNull { it.name == name }

    /**
     * The bytes of a small member, one letter each; null when they cannot be read, and the archive is then no more than a ZIP.
     *
     * @throws NotReadable when it says to inflate more than any honest member does
     */
    fun contentOf(member: Member): String? {
        if (member.size > member.compressedSize.coerceIn(1, MAX_COMPRESSED) * MAX_RATIO) throw NotReadable("a member that inflates more than $MAX_RATIO times")
        if (member.method != STORED && member.method != DEFLATED || member.flags and (PATCHED or STRONGLY_ENCRYPTED) != 0) return null
        val at = contentStart(member) ?: return null
        val compressed = file.readWithin(at, minOf(member.compressedSize, MAX_COMPRESSED).toInt())
        val bytes = when {
            member.method == DEFLATED -> inflated(compressed, member.size.toInt())
            compressed.size >= minOf(member.compressedSize, member.size) -> compressed.copyOf(minOf(compressed.size, member.size.toInt()))
            else -> null
        } ?: return null
        return String(bytes, Charsets.ISO_8859_1).takeIf { CRC32().apply { update(bytes) }.value == member.crc }
    }

    private fun contentStart(member: Member): Long? {
        if (member.headerAt < 0) return null
        val header = file.readWithin(member.headerAt, HEADER_BYTES)
        if (header.size < HEADER_BYTES || !header.startsWith("PK\u0003\u0004")) return null
        val nameBytes = file.readWithin(member.headerAt + HEADER_BYTES, header.short(26))
        val name = if (header.short(6) and UTF_8_NAME != 0) nameBytes.utf8OrNull() else nameBytes.toString(Charsets.ISO_8859_1)
        if (name != member.listedName) return null
        val start = member.headerAt + HEADER_BYTES + header.short(26) + header.short(28)
        val end = endOf(member)
        return start.takeIf { member.compressedSize <= end - it || end == member.headerAt }
    }

    /** Where the next member, or the list of them, begins. */
    private fun endOf(member: Member): Long {
        val inOrder = members.sortedBy { it.headerAt }
        return inOrder.getOrNull(inOrder.indexOfFirst { it === member } + 1)?.headerAt ?: directoryAt
    }

    private fun inflated(compressed: ByteArray, size: Int): ByteArray? {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(compressed)
            val bytes = ByteArray(size)
            var filled = 0
            while (filled < size && !inflater.finished()) {
                val read = inflater.inflate(bytes, filled, size - filled)
                if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                filled += read
            }
            bytes.copyOf(filled)
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    companion object {
        private const val END_BYTES = 22
        private const val END_64_BYTES = 56
        private const val LOCATOR_64_BYTES = 20
        private const val ENTRY_BYTES = 46
        private const val HEADER_BYTES = 30
        private const val MAX_COMMENT = 0xFFFF
        private const val MAX_MEMBERS = 10_000

        /**
         * About 400 bytes for each of so many members. Naming them is the work a made archive can put on a phone, as putting
         * marks in their order (NFC) takes the square of a name's length: with [MAX_NAME_BYTES] the worst list of this
         * length takes 1.3 s on a PC, and one name of 64 KiB alone took 0.6 s. The Hub takes both, and stops after 120 s.
         */
        private const val MAX_LIST_BYTES = 4L * 1024 * 1024

        /** A path of 680 syllables of Hangul, or of 220 as macOS spells them. */
        private const val MAX_NAME_BYTES = 2048
        private const val MAX_RATIO = 200
        private const val MAX_COMPRESSED = 64L * 1024
        private const val MAX_VERSION = 63
        private const val IN_64 = 0xFFFFFFFFL
        private const val ENCRYPTED = 0x1
        private const val PATCHED = 0x20
        private const val STRONGLY_ENCRYPTED = 0x40
        private const val UTF_8_NAME = 0x800
        private const val STORED = 0
        private const val DEFLATED = 8
        private const val EXTRA_64 = 0x0001
        private const val EXTRA_UNICODE_NAME = 0x7075
        private const val FILE_TYPE = 0xF000L
        private const val LINK = 0xA000L

        fun read(file: FileBytes): ZipNames {
            val end = endOfList(file)
            val directoryAt = end.at - end.listBytes
            if (directoryAt < 0 || end.listBytes < 0) throw NotReadable("a list of members outside the file")
            if (end.listBytes > MAX_LIST_BYTES) throw NotReadable("a list of members of ${end.listBytes} bytes")
            val list = file.readWithin(directoryAt, end.listBytes.toInt())
            val before = directoryAt - end.listAt
            val members = mutableListOf<Member>()
            val shown = mutableSetOf<String>()
            var at = 0
            while (at < end.listBytes) {
                if (at + ENTRY_BYTES > list.size || !list.startsWith("PK\u0001\u0002", at)) throw NotReadable("a damaged list of members")
                if (members.size == MAX_MEMBERS) throw NotReadable("more than $MAX_MEMBERS members")
                val entry = Entry(list, at)
                members += entry.member(before)
                if (!shown.add(entry.shownName())) throw NotReadable("a member listed twice")
                at += ENTRY_BYTES + entry.nameBytes + entry.extraBytes + entry.commentBytes
            }
            return ZipNames(file, members, directoryAt)
        }

        /** The end record: where it is, and how many bytes the list has and where it says it begins. */
        private class End(val at: Long, val listBytes: Long, val listAt: Long)

        private fun endOfList(file: FileBytes): End {
            val tailAt = maxOf(file.size - MAX_COMMENT - END_BYTES, 0)
            val tail = file.readWithin(tailAt, MAX_COMMENT + END_BYTES)
            val last = tail.size - END_BYTES
            if (last < 0) throw NotReadable("no end record")
            fun isEnd(at: Int) = tail.startsWith("PK\u0005\u0006", at)
            val at = if (isEnd(last) && tail.short(last + 20) == 0) last else (tail.size - 4 downTo 0).firstOrNull(::isEnd) ?: -1
            if (at !in 0..last) throw NotReadable("no end record")
            return end64(file, tailAt + at) ?: End(tailAt + at, tail.int(at + 12), tail.int(at + 16))
        }

        /** The end record of a large archive, which stands before the usual one; null when there is none. */
        private fun end64(file: FileBytes, usualAt: Long): End? {
            val locatorAt = usualAt - LOCATOR_64_BYTES
            if (locatorAt < 0) return null
            val locator = file.readWithin(locatorAt, LOCATOR_64_BYTES)
            if (!locator.startsWith("PK\u0006\u0007")) return null
            val saidAt = locator.long(8)
            val rightBefore = locatorAt - END_64_BYTES
            if (locator.int(4) != 0L || locator.int(16) > 1 || saidAt < 0 || saidAt > rightBefore) throw NotReadable("a damaged ZIP64 locator")
            val atSaid = file.readWithin(saidAt, END_64_BYTES)
            val (at, record) = if (atSaid.startsWith("PK\u0006\u0006")) saidAt to atSaid else rightBefore to file.readWithin(rightBefore, END_64_BYTES)
            if (!record.startsWith("PK\u0006\u0006")) throw NotReadable("no ZIP64 end record")
            val listBytes = record.long(40)
            val listAt = record.long(48)
            if (listAt < 0 || listAt + listBytes != saidAt || record.long(4) + 12 != END_64_BYTES + (rightBefore - at)) throw NotReadable("a damaged ZIP64 end record")
            return End(at, listBytes, listAt)
        }

        /** One member as the list has it. A name or a field cut off by the end of the list is read as far as it goes. */
        private class Entry(private val list: ByteArray, private val at: Int) {
            val nameBytes = list.short(at + 28)
            val extraBytes = list.short(at + 30)
            val commentBytes = list.short(at + 32)
            private val flags = list.short(at + 8)
            private val rawName = part(at + ENTRY_BYTES, nameBytes).also { if (it.size > MAX_NAME_BYTES) throw NotReadable("a name of ${it.size} bytes") }
            private val rawNameCrc by lazy { CRC32().apply { update(rawName) }.value }
            private val extra = part(at + ENTRY_BYTES + nameBytes, extraBytes)
            private val listedName = if (flags and UTF_8_NAME != 0) utf8(rawName) else rawName.toString(Charsets.ISO_8859_1)
            private var unicodeName: String? = null

            private fun part(from: Int, count: Int) = list.copyOfRange(minOf(from, list.size), minOf(from + count, list.size))

            fun member(before: Long): Member {
                if (list.short(at + 6) and 0xFF > MAX_VERSION) throw NotReadable("a member of a later version")
                var compressedSize = list.int(at + 20)
                var size = list.int(at + 24)
                var headerAt = list.int(at + 42)
                var from = 0
                while (extra.size - from >= 4) {
                    val kind = extra.short(from)
                    val end = from + 4 + extra.short(from + 2)
                    if (end > extra.size) throw NotReadable("a damaged extra field")
                    val field = extra.copyOfRange(from + 4, end)
                    if (kind == EXTRA_64) {
                        var read = 0
                        fun next(): Long {
                            if (read + 8 > field.size) throw NotReadable("a damaged ZIP64 field")
                            return field.long(read).also { read += 8 }.let { if (it < 0) Long.MAX_VALUE else it }
                        }
                        if (size == IN_64) size = next()
                        if (compressedSize == IN_64) compressedSize = next()
                        if (headerAt == IN_64) headerAt = next()
                    }
                    if (kind == EXTRA_UNICODE_NAME) readUnicodeName(field)
                    from = end
                }
                val name = (unicodeName ?: listedName).substringBefore('\u0000')
                refuseUnsafe(name)
                return Member(name, listedName, flags, list.short(at + 10), list.int(at + 16), compressedSize, size, headerAt + before)
            }

            /** Version 1, the CRC of the name in the list, and the name. */
            private fun readUnicodeName(field: ByteArray) {
                if (field.size < 5) throw NotReadable("a damaged Unicode name")
                if (field.unsigned(0) != 1 || field.int(1) != rawNameCrc) return
                if (field.size - 5 > MAX_NAME_BYTES) throw NotReadable("a name of ${field.size - 5} bytes")
                utf8(field.copyOfRange(5, field.size)).takeIf { it.isNotEmpty() }?.let { unicodeName = it }
            }

            private fun refuseUnsafe(name: String) {
                val parts = name.replace('\\', '/').split('/')
                val hasDrive = name.isNotEmpty() && name.startsWith(":", Character.charCount(name.codePointAt(0)))
                if (parts.size > 1 && parts[0].isEmpty() || hasDrive || ".." in parts) throw NotReadable("a member outside the archive")
                if (list.int(at + 38) shr 16 and FILE_TYPE == LINK) throw NotReadable("a member that is a link")
                if (flags and ENCRYPTED != 0) throw NotReadable("an encrypted member")
            }

            /**
             * The name a person sees, by which two members are the same. One without the UTF-8 flag is UTF-8 when it reads as
             * that, else CP949, whose letters stand here as their bytes, as only whether two names are the same is asked.
             * So a name in CP949 is another one here than the same name in UTF-8, and two in CP949 are different though Unicode
             * unites their letters (some Hanja of KS X 1001, and the ohm sign with omega). The Hub refuses such an archive for a
             * member listed twice; it is a ZIP here.
             */
            fun shownName(): String {
                val name = when {
                    flags and UTF_8_NAME != 0 || unicodeName != null -> (unicodeName ?: listedName).substringBefore('\u0000')
                    else -> rawName.takeWhile { it != 0.toByte() }.toByteArray().let { it.utf8OrNull() ?: it.inPrivateLetters() }
                }
                val shown = Normalizer.normalize(name.replace('\\', '/'), Normalizer.Form.NFC).replace(NOT_SHOWN, "\uFFFD")
                return shown.ifEmpty { throw NotReadable("a member without a name") }
            }
        }

        /** Control characters, ends of lines and paragraphs, and what turns the direction of writing. */
        private val NOT_SHOWN = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u2028-\\u202e\\u2066-\\u2069]")

        private fun ByteArray.utf8OrNull(): String? = if (isUtf8(this, isWhole = true)) toString(Charsets.UTF_8) else null

        /** Each byte past ASCII as a letter of the private use area, so none of them is taken for a control character. */
        private fun ByteArray.inPrivateLetters(): String =
            indices.joinToString("") { at -> unsigned(at).let { if (it < 0x80) it.toChar() else '\uE000' + it }.toString() }

        private fun utf8(bytes: ByteArray): String = bytes.utf8OrNull() ?: throw NotReadable("a name that is not UTF-8")
    }
}
