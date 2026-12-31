package campuslife.android.data

import java.text.BreakIterator

/**
 * The most bytes, in UTF-8, one text of a row takes: a note, a title or a body, a hundred thousand Hangul syllables. SQLite
 * writes a row of any length, and Android reads none back that is over the 2 MB of a CursorWindow: every list with that row
 * fails from then on. A screen refuses a longer text before it is stored and keeps it typed.
 */
const val TEXT_BYTES = 300_000

/** The most bytes the texts of one row take together, whoever makes it; the rest of the 2 MB is for its other columns. */
private const val ROW_BYTES = 2_000_000

/** Whether [text] is longer than one text of a row may be. */
fun isTooLong(text: String): Boolean = isOver(TEXT_BYTES, text)

/** Refuses a row of [texts] that could be written and not be read again. */
internal fun requireReadable(vararg texts: String) = check(!isOver(ROW_BYTES, *texts)) { "a row of ${texts.sumOf { it.length }} characters could not be read again" }

/** A unit of UTF-16 takes three bytes of UTF-8 at most, so most texts need no counting. */
private fun isOver(bytes: Int, vararg texts: String): Boolean =
    texts.sumOf { it.length.toLong() } * 3 > bytes && texts.sumOf { bytesOf(it).toLong() } > bytes

internal fun bytesOf(text: String): Int = text.toByteArray(Charsets.UTF_8).size

/** The first [chars] characters of [text], cut where a grapheme ends (java.text.BreakIterator, API 1). */
internal fun beginningOf(text: String, chars: Int): String {
    if (text.length <= chars) return text
    val graphemes = BreakIterator.getCharacterInstance().apply { setText(text) }
    val end = if (graphemes.isBoundary(chars)) chars else graphemes.preceding(chars)
    // One grapheme alone is longer than that: it is cut.
    return text.substring(0, if (end > 0) end else chars)
}

/** [text] in pieces of at most [chars] characters, each ending at a line's end where there is one: together they are the text. */
internal fun piecesOf(text: String, chars: Int): List<String> = buildList {
    var from = 0
    while (from < text.length) {
        val ahead = text.substring(from, minOf(from + chars + 1, text.length))
        val line = ahead.lastIndexOf('\n', chars - 1) + 1
        val piece = if (ahead.length <= chars) ahead else if (line > 0) ahead.substring(0, line) else beginningOf(ahead, chars)
        add(piece)
        from += piece.length
    }
}

/**
 * [words] as the body of an Item: whole, or, when they are longer than a text of a row may be, their beginning and a line that
 * says so.
 */
internal fun bodyOf(words: String): String {
    if (!isTooLong(words)) return words
    var bytes = bytesOf(CUT)
    val end = words.indices.first { at ->
        bytes += bytesOfChar(words[at])
        bytes > TEXT_BYTES
    }
    return beginningOf(words, end) + CUT
}

/** What a character takes in UTF-8, each half of a pair two of its four bytes. */
private fun bytesOfChar(char: Char): Int = when {
    char.code < 0x80 -> 1
    char.code < 0x800 || char.isSurrogate() -> 2
    else -> 3
}

/** The shortened [body] as it is once the original with the whole is deleted; null when it does not say that there is one. */
internal fun withoutOriginal(body: String): String? = if (body.endsWith(CUT)) body.removeSuffix(CUT) + CUT_ALONE else null

/** No longer than [CUT], as a body may be as long as one may be. */
private const val CUT_ALONE = "\n\n(글이 너무 길어 여기까지만 적었습니다. 전체가 든 원본은 영구 삭제했습니다.)"

/** What a body that holds only the beginning ends with. */
private const val CUT = "\n\n(글이 너무 길어 여기까지만 적었습니다. 전체는 담은 원본에 그대로 있습니다.)"
