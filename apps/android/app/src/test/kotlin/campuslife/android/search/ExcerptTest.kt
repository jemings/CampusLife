package campuslife.android.search

import android.icu.text.BreakIterator
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** A result shows the words found in what is around them. */
@RunWith(AndroidJUnit4::class)
class ExcerptTest {
    private fun hit(title: String, vararg others: String) = Hit(Hit.What.ITEM, "id", null, title, null, null, null, others.toList())

    private fun Excerpt.marked(): List<String> = found.map { text.substring(it.first, it.last + 1) }

    @Test
    fun `the words are marked where they are, as they were written`() {
        val marked = marksIn("B-Tree  와 자료구조", wordsOf("ｂ-tree 자료"))

        assertEquals(listOf("B-Tree", "자료"), marked.map { "B-Tree  와 자료구조".substring(it.first, it.last + 1) })
    }

    @Test
    fun `a word found in a long text is shown with what is around it, on one line`() {
        val body = "가".repeat(100) + "\n앞의 트리를 돌아\n본다 " + "나".repeat(100)

        val excerpt = excerptsOf(hit("필기", body), wordsOf("트리")).single()

        assertEquals(listOf("트리"), excerpt.marked())
        assertEquals("…" + "가".repeat(26) + " 앞의 트리를 돌아 본다 " + "나".repeat(52) + "…", excerpt.text)
    }

    @Test
    fun `a word in the name needs no excerpt, and each other word has one`() {
        val excerpts = excerptsOf(hit("트리 과제", "x".repeat(200) + "금요일", "제출처"), wordsOf("트리 금요일 제출"))

        assertEquals(listOf(listOf("금요일"), listOf("제출")), excerpts.map { it.marked() })
        assertEquals(emptyList<Excerpt>(), excerptsOf(hit("트리 과제", "트리"), wordsOf("트리")))
    }

    @Test
    fun `one excerpt that holds two words serves both`() {
        val excerpts = excerptsOf(hit("", "금요일 제출"), wordsOf("제출 금요일"))

        assertEquals(listOf(listOf("금요일", "제출")), excerpts.map { it.marked() })
    }

    @Test
    fun `no excerpt begins or ends inside what shows as one character`() {
        for (one in WHOLE) for (pad in 0..70) {
            val body = one.repeat(20) + "x".repeat(pad) + "트리" + "y".repeat(pad) + one.repeat(40)

            val inner = excerptsOf(hit("", body), wordsOf("트리")).single().text.removeSurrounding("…")

            val edges = edgesOf(body)
            val at = body.indexOf(inner)
            assertEquals("$one $pad", true to true, (at in edges) to (at + inner.length in edges))
        }
    }

    /** The word typed is a part of what shows: a hand of any skin, a letter with its marks, the first of a family. */
    @Test
    fun `the bold part has whole characters`() {
        for ((typed, whole) in listOf("👍" to "👍🏽", "👨" to "👨‍👩‍👧‍👦", "❤" to "❤️", "q" to "q̃")) {
            val text = "가 ${whole}나"

            assertEquals(listOf(whole), marksIn(text, wordsOf(typed)).map { text.substring(it.first, it.last + 1) })
            assertEquals(listOf(whole), excerptsOf(hit("", text), wordsOf(typed)).single().marked())
        }
    }

    private fun edgesOf(text: String): Set<Int> {
        val breaks = BreakIterator.getCharacterInstance().apply { setText(text) }
        return generateSequence(breaks.first()) { breaks.next() }.takeWhile { it != BreakIterator.DONE }.toSet()
    }

    private companion object {
        /** A family, a flag, a skin tone, a letter with a mark that is no letter of its own, a variation selector and a character of two. */
        val WHOLE = listOf("👨‍👩‍👧‍👦", "🇰🇷", "👍🏽", "q̃", "❤️", "𝒳")
    }
}
