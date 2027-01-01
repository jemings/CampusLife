package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.owner.OwnerVector
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The cases services/agent/tests/owner_cases.py made and the Hub answered (D50), answered from the app's own tables; what
 * always holds is asked of them after each. The build runs it only when there are some.
 */
@RunWith(AndroidJUnit4::class)
class RoomOwnerComparisonTest {
    private val cases = File(checkNotNull(System.getProperty("campuslife.owner.cases")) { "the build sets campuslife.owner.cases" })
    private val db = memoryDatabase()

    @After
    fun close() = db.close()

    @Test
    fun `every case of the store is answered as the Hub answered it`() {
        val asked = sortedMapOf<String, Int>()
        val wrong = mutableListOf<Pair<OwnerVector, List<String>>>()
        for (case in OwnerVector.lines(cases).filter { it.operation in LEAST }) {
            asked.merge(case.operation, 1, Int::plus)
            val store = RoomSeededStore(db)
            val differences = runCatching { case.differences { store } + store.broken() }.getOrElse { listOf(it.stackTraceToString().take(STACK)) }
            if (differences.isNotEmpty()) wrong += case to differences
        }

        println("cases replayed: $asked, answered otherwise: ${wrong.size}")
        assertEquals("", wrong.sortedBy { it.first.toString().length }.take(SHOWN).joinToString("\n\n") { (case, all) -> all.joinToString("\n") + "\n$case" })
        for ((operation, least) in LEAST) assertTrue("$least cases of $operation, not ${asked[operation]}", (asked[operation] ?: 0) >= least)
    }

    private companion object {
        const val STACK = 1500
        const val SHOWN = 5

        /** The operations that write to a store; the others are the module's own (OwnerComparisonTest). */
        val LEAST = mapOf("apply" to 3000, "purge" to 900, "purge_capture" to 900, "expire" to 900)
    }
}
