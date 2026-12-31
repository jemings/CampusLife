package campuslife.owner

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * Whether bytes are text in an encoding, told without the platform's decoders: Android's and the JDK's do not agree on what
 * CP949 holds, nor on a letter cut off by the end of a sample.
 */

/** A byte order mark and the encoding it says. */
internal enum class ByteOrderMark(private val mark: String, private val length16: Boolean, private val lowFirst: Boolean) {
    UTF_8("\u00ef\u00bb\u00bf", false, false),
    UTF_16_LOW_FIRST("\u00ff\u00fe", true, true),
    UTF_16_HIGH_FIRST("\u00fe\u00ff", true, false),
    ;

    val length: Int get() = mark.length

    fun starts(bytes: ByteArray): Boolean = bytes.startsWith(mark)

    /** [isWhole] is false when the bytes are the first of a longer file: a letter cut off at the end is no fault then. */
    fun decodes(bytes: ByteArray, isWhole: Boolean): Boolean = if (length16) isUtf16(bytes, lowFirst, isWhole) else isUtf8(bytes, isWhole)
}

internal fun byteOrderMarkOf(bytes: ByteArray): ByteOrderMark? = ByteOrderMark.entries.firstOrNull { it.starts(bytes) }

/** Bytes without a byte order mark that are UTF-8 or CP949 and hold no NUL. */
internal fun isPlainText(bytes: ByteArray, isWhole: Boolean): Boolean = 0.toByte() !in bytes && (isUtf8(bytes, isWhole) || isCp949(bytes, isWhole))

/**
 * [bytes], the whole of a text or as much of its beginning as is read, in the encoding [mediaType] found it to be a text in. A
 * letter the end cut off is left out, and what is no letter shows as U+FFFD.
 */
fun textOf(bytes: ByteArray): String {
    val mark = byteOrderMarkOf(bytes)
    val sample = bytes.copyOf(minOf(bytes.size, TEXT_SAMPLE_BYTES))
    val charset = when {
        mark == ByteOrderMark.UTF_16_LOW_FIRST -> Charsets.UTF_16LE
        mark == ByteOrderMark.UTF_16_HIGH_FIRST -> Charsets.UTF_16BE
        mark == null && !isUtf8(sample, isWhole = false) && isCp949(sample, isWhole = false) -> charset("windows-949")
        else -> Charsets.UTF_8
    }
    val rest = ByteBuffer.wrap(bytes, mark?.length ?: 0, bytes.size - (mark?.length ?: 0))
    val letters = CharBuffer.allocate(rest.remaining())
    charset.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE).decode(rest, letters, false)
    return letters.flip().toString()
}

internal fun isUtf8(bytes: ByteArray, isWhole: Boolean): Boolean {
    var at = 0
    while (at < bytes.size) {
        val lead = bytes.unsigned(at)
        val following = when (lead) {
            in 0x00..0x7F -> 0
            in 0xC2..0xDF -> 1
            in 0xE0..0xEF -> 2
            in 0xF0..0xF4 -> 3
            else -> return false
        }
        for (n in 1..following) {
            if (at + n >= bytes.size) return !isWhole
            // The second byte is what rules out a letter written longer than needed, a surrogate, and one past U+10FFFF.
            val allowed = when {
                n > 1 -> 0x80..0xBF
                lead == 0xE0 -> 0xA0..0xBF
                lead == 0xED -> 0x80..0x9F
                lead == 0xF0 -> 0x90..0xBF
                lead == 0xF4 -> 0x80..0x8F
                else -> 0x80..0xBF
            }
            if (bytes.unsigned(at + n) !in allowed) return false
        }
        at += 1 + following
    }
    return true
}

private fun isUtf16(bytes: ByteArray, lowFirst: Boolean, isWhole: Boolean): Boolean {
    fun unit(at: Int): Char {
        val (one, other) = bytes.unsigned(at) to bytes.unsigned(at + 1)
        return (if (lowFirst) other shl 8 or one else one shl 8 or other).toChar()
    }
    var at = 0
    while (at + 1 < bytes.size) {
        val letter = unit(at)
        at += 2
        if (letter.isLowSurrogate()) return false
        if (letter.isHighSurrogate()) {
            if (at + 1 >= bytes.size) return !isWhole
            if (!unit(at).isLowSurrogate()) return false
            at += 2
        }
    }
    return at == bytes.size || !isWhole
}

internal fun isCp949(bytes: ByteArray, isWhole: Boolean): Boolean {
    var at = 0
    while (at < bytes.size) {
        val lead = bytes.unsigned(at)
        if (lead < 0x80) {
            at++
            continue
        }
        if (at + 1 >= bytes.size) return !isWhole
        if (cp949SecondBytes(lead).none { bytes.unsigned(at + 1) in it }) return false
        at += 2
    }
    return true
}

private val EXTENDED = listOf(0x41..0x5A, 0x61..0x7A)
private val FULL_ROW = EXTENDED + listOf(0x81..0xFE)
private val KS_X_1001_ROW = listOf(0xA1..0xFE)

/** The bytes that make a letter after [lead], as Python's cp949 has them; the last row of each range that is not full is by itself. */
private fun cp949SecondBytes(lead: Int): List<IntRange> = when (lead) {
    0xA2 -> EXTENDED + listOf(0x81..0xE7)
    0xA5 -> EXTENDED + listOf(0x81..0xAA, 0xB0..0xB9, 0xC1..0xD8, 0xE1..0xF8)
    0xA6 -> EXTENDED + listOf(0x81..0xE4)
    0xA7 -> EXTENDED + listOf(0x81..0xEF)
    0xA8 -> EXTENDED + listOf(0x81..0xA4, 0xA6..0xA6, 0xA8..0xAF, 0xB1..0xFE)
    0xAA -> EXTENDED + listOf(0x81..0xF3)
    0xAB -> EXTENDED + listOf(0x81..0xF6)
    0xAC -> EXTENDED + listOf(0x81..0xC1, 0xD1..0xF1)
    0xAD, 0xAE, 0xAF -> EXTENDED + listOf(0x81..0xA0)
    in 0x81..0xC5 -> FULL_ROW
    0xC6 -> listOf(0x41..0x52, 0xA1..0xFE)
    0xC7, 0xC8, in 0xCA..0xFD -> KS_X_1001_ROW
    else -> emptyList()
}
