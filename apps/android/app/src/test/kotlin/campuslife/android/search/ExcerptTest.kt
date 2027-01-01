package campuslife.android.search

import org.junit.Assert.assertEquals
import org.junit.Test

/** A result shows the words found in what is around them. */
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
}
