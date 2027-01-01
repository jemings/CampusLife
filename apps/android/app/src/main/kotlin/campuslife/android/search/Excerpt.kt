package campuslife.android.search

/** A stretch of a text around words found, on one line, and where in it they are. */
data class Excerpt(val text: String, val found: List<IntRange>)

/** Where the [words] of a search are in [text], which is in NFC, in the order they come and none over another. */
fun marksIn(text: String, words: List<String>): List<IntRange> {
    val origins = ArrayList<Int>(text.length)
    val folded = fold(text, origins)
    val ranges = words.flatMap { word ->
        generateSequence(folded.indexOf(word)) { folded.indexOf(word, it + word.length) }.takeWhile { it >= 0 }
            .map { origins[it]..origins[it + word.length - 1] }.toList()
    }.sortedBy { it.first }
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

private fun around(text: String, mark: IntRange, words: List<String>): Excerpt {
    var from = (mark.first - BEFORE).coerceAtLeast(0)
    var to = (mark.last + 1 + AFTER).coerceAtMost(text.length)
    // Half of a pair of surrogates is no character.
    if (from > 0 && text[from].isLowSurrogate()) from--
    if (to < text.length && text[to].isLowSurrogate()) to++
    val line = text.substring(from, to).map { if (it.isWhitespace()) ' ' else it }.joinToString("")
    val shown = (if (from > 0) "…" else "") + line + (if (to < text.length) "…" else "")
    return Excerpt(shown, marksIn(shown, words))
}

private const val BEFORE = 30
private const val AFTER = 60

/** More would leave the list a few results to a screen. */
private const val MOST = 3
