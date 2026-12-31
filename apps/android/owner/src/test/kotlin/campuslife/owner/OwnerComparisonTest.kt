package campuslife.owner

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases services/agent/tests/owner_cases.py made and the Hub answered (D50). The build runs it only when there are some. */
class OwnerComparisonTest {
    private val cases = File(checkNotNull(System.getProperty("campuslife.owner.cases")) { "the build sets campuslife.owner.cases" })

    @Test
    fun `every case is answered as the Hub answered it`() {
        val asked = sortedMapOf<String, Int>()
        val wrong = mutableListOf<Pair<OwnerVector, List<String>>>()
        for (case in OwnerVector.lines(cases)) {
            asked.merge(case.operation, 1, Int::plus)
            val differences = runCatching { case.differences(::MemoryStore) }.getOrElse { listOf(it.stackTraceToString().take(STACK)) }
            if (differences.isNotEmpty()) wrong += case to differences
        }

        println("cases replayed: $asked, answered otherwise: ${wrong.size}")
        assertTrue("there are cases", asked.isNotEmpty())
        assertEquals("", wrong.sortedBy { it.first.toString().length }.take(SHOWN).joinToString("\n\n") { (case, all) -> all.joinToString("\n") + "\n$case" })
    }

    private companion object {
        const val STACK = 1500

        /** The shortest are the easiest to cut down to a vector. */
        const val SHOWN = 5
    }
}
