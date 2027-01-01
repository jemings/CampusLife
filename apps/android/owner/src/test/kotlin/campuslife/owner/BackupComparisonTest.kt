package campuslife.owner

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases packages/api-contracts/tests/backup_cases.py made and the reference answered (D54). The build runs it only when there are some. */
class BackupComparisonTest {
    private val cases = File(checkNotNull(System.getProperty("campuslife.backup.cases")) { "the build sets campuslife.backup.cases" }, "next.jsonl")

    @Test
    fun `every case is answered as the reference answered it`() {
        var asked = 0
        val wrong = mutableListOf<String>()
        cases.forEachLine { line ->
            asked++
            val case = NextCase("case $asked", rowJson(line))
            runCatching { case.difference() }.getOrElse { it.stackTraceToString() }?.let { wrong += it }
        }

        println("backups compared: $asked, answered otherwise: ${wrong.size}")
        assertEquals("", wrong.sortedBy { it.length }.take(3).joinToString("\n\n") { it.take(3_000) })
        assertTrue("$asked cases", asked >= 2_000)
    }
}
