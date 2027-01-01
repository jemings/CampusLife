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
        val answers = sortedMapOf<String, MutableSet<String?>>()
        val wrong = mutableListOf<Pair<OwnerVector, List<String>>>()
        for (case in OwnerVector.lines(cases)) {
            asked.merge(case.operation, 1, Int::plus)
            if (case.operation in KINDS) answers.getOrPut(case.operation, ::mutableSetOf) += case.answer
            val differences = runCatching { case.differences(::MemoryStore) }.getOrElse { listOf(it.stackTraceToString().take(STACK)) }
            if (differences.isNotEmpty()) wrong += case to differences
        }

        println("cases replayed: $asked, answered otherwise: ${wrong.size}")
        assertEquals("", wrong.sortedBy { it.first.toString().length }.take(SHOWN).joinToString("\n\n") { (case, all) -> all.joinToString("\n") + "\n$case" })
        // Last, so that one case made alone to be looked into shows what is wrong with it first.
        for ((operation, least) in LEAST) assertTrue("$least cases of $operation, not ${asked[operation]}", (asked[operation] ?: 0) >= least)
        for ((operation, kinds) in KINDS) assertTrue("$operation has $kinds kinds of answer, not ${answers[operation]}", answers.getValue(operation).size >= kinds)
    }

    private companion object {
        const val STACK = 1500

        /** A run says nothing of an operation it leaves out, nor of files that are all alike. */
        val LEAST = mapOf("apply" to 3000, "purge" to 900, "purge_capture" to 900, "media_type" to 1800, "canonical_json" to 300, "expire" to 900)
        val KINDS = mapOf("purge" to 2, "purge_capture" to 2, "media_type" to 20)

        /** The shortest are the easiest to cut down to a vector. */
        const val SHOWN = 5
    }
}
