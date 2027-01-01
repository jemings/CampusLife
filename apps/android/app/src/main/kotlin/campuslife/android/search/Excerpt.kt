package campuslife.android.search

import android.icu.text.BreakIterator

/** A stretch of a text around words found, on one line, and where in it they are. */
data class Excerpt(val text: String, val found: List<IntRange>)

/**
 * Where the [words] of a search are in [text], which is in NFC, in the order they come and none over another. What shows as one
 * character is in them whole.
 */
fun marksIn(text: String, words: List<String>): List<IntRange> {
    val origins = ArrayList<Int>(text.length)
    val folded = fold(text, origins)
    val ranges = words.flatMap { word ->
        generateSequence(folded.indexOf(word)) { folded.indexOf(word, it + word.length) }.takeWhile { it >= 0 }
            .map { origins[it]..origins[it + word.length - 1] }.toList()
    }.wholeIn(text).sortedBy { it.first }
    val apart = ArrayList<IntRange>(ranges.size)
    for (range in ranges) {
        val before = apart.lastOrNull()
        if (before != null && range.first <= before.last + 1) {
            apart[apart.lastIndex] = before.first..maxOf(before.last, range.last)
        } else {
            apart.add(range)
        }
    }
    return apart
}

/** What shows of the [words] that [hit] does not have in its name: a stretch around each, one for those near each other. */
fun excerptsOf(hit: Hit, words: List<String>): List<Excerpt> {
    val named = fold(hit.title)
    val sought = words.filterNot { it in named }.toMutableList()
    val excerpts = ArrayList<Excerpt>()
    for (text in hit.others) {
        if (sought.isEmpty() || excerpts.size == MOST) break
        val folded = fold(text)
        while (excerpts.size < MOST) {
            val word = sought.firstOrNull { it in folded } ?: break
            val excerpt = around(text, marksIn(text, listOf(word)).first(), words)
            val shown = fold(excerpt.text)
            excerpts.add(excerpt)
            sought.removeAll { it in shown }
            sought.remove(word)
        }
    }
    return excerpts
}

/** These stretches of [text], each widened to begin and end between what shows as one character: a flag, a family, a letter with its marks. */
private fun List<IntRange>.wholeIn(text: String): List<IntRange> {
    if (isEmpty()) return this
    val characters = BreakIterator.getCharacterInstance().apply { setText(text) }
    return map { range ->
        val end = range.last + 1
        val from = if (characters.isBoundary(range.first)) range.first else characters.preceding(range.first)
        from until if (characters.isBoundary(end)) end else characters.following(end)
    }
}

private fun around(text: String, mark: IntRange, words: List<String>): Excerpt {
    val near = (mark.first - BEFORE).coerceAtLeast(0)..(mark.last + AFTER).coerceAtMost(text.lastIndex)
    val stretch = listOf(near).wholeIn(text).single()
    val line = text.substring(stretch).map { if (it.isWhitespace()) ' ' else it }.joinToString("")
    val shown = (if (stretch.first > 0) "…" else "") + line + (if (stretch.last < text.lastIndex) "…" else "")
    return Excerpt(shown, marksIn(shown, words))
}

private const val BEFORE = 30
private const val AFTER = 60

/** More would leave the list a few results to a screen. */
private const val MOST = 3
