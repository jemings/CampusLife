package campuslife.android.search

import java.text.Normalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What makes two texts the same to search. */
class FoldTest {
    @Test
    fun `a text typed in parts is the text typed whole`() {
        val whole = "자료구조 café"
        val parts = Normalizer.normalize(whole, Normalizer.Form.NFD)

        assertEquals(fold(whole), fold(parts))
    }

    @Test
    fun `case, full-width letters and runs of space make no difference`() {
        assertEquals("b-tree 101!", fold("Ｂ－Ｔｒｅｅ　　１０１！"))
        assertEquals("b tree", fold("  B \n\t TREE  "))
    }

    @Test
    fun `the words of a query are told apart by space, each once`() {
        assertEquals(listOf("트리", "b"), wordsOf(" 트리  Ｂ 트리 "))
        assertTrue(wordsOf(" \n ").isEmpty())
    }
}
