package campuslife.android.search

import java.text.Normalizer

/**
 * [text] as search compares it: NFC, a full-width letter as the ordinary one, lower case, and a run of space as one, with none
 * at either end. [origins], when given, is told for each character of the result where it begins in the NFC of [text].
 */
fun fold(text: String, origins: MutableList<Int>? = null): String {
    val composed = nfcOf(text)
    val folded = StringBuilder(composed.length)
    var spaceAt = -1
    var at = 0
    while (at < composed.length) {
        val point = composed.codePointAt(at)
        if (Character.isWhitespace(point) || Character.isSpaceChar(point)) {
            if (folded.isNotEmpty() && spaceAt < 0) spaceAt = at
        } else {
            if (spaceAt >= 0) {
                folded.append(' ')
                origins?.add(spaceAt)
                spaceAt = -1
            }
            val narrow = if (point in FULL_WIDTH) point - TO_NARROW else point
            val added = folded.length
            folded.appendCodePoint(Character.toLowerCase(narrow))
            if (origins != null) repeat(folded.length - added) { origins.add(at + it) }
        }
        at += Character.charCount(point)
    }
    return folded.toString()
}

/** The words a search for [query] must all find. */
fun wordsOf(query: String): List<String> = fold(query).split(' ').filter { it.isNotEmpty() }.distinct()

/** [text] in NFC, which what [fold] tells of places is of. */
fun nfcOf(text: String): String = if (Normalizer.isNormalized(text, Normalizer.Form.NFC)) text else Normalizer.normalize(text, Normalizer.Form.NFC)

/** The full-width forms of the printing characters of ASCII, each this far from its own. */
private val FULL_WIDTH = 0xFF01..0xFF5E
private const val TO_NARROW = 0xFEE0
