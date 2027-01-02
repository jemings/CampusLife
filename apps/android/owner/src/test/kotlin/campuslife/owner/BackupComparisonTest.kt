package campuslife.owner

import java.io.File
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases packages/api-contracts/tests/backup_cases.py made and the reference answered (D54). The build runs it only when there are some. */
class BackupComparisonTest {
    private val cases = File(checkNotNull(System.getProperty("campuslife.backup.cases")) { "the build sets campuslife.backup.cases" })

    @Test
    fun `every next commit is as the reference has it`() = compare("next") { name, case -> NextCase(name, case).difference() }

    @Test
    fun `every commit that is read gives or is refused what the reference says`() = compare("read") { name, case -> ReadCase(name, case).difference() }

    private fun compare(kind: String, difference: (String, JsonObject) -> String?) {
        var asked = 0
        val wrong = mutableListOf<String>()
        File(cases, "$kind.jsonl").forEachLine { line ->
            asked++
            runCatching { difference("case $asked", rowJson(line)) }.getOrElse { it.stackTraceToString() }?.let { wrong += it }
        }

        println("backups compared, $kind: $asked, answered otherwise: ${wrong.size}")
        assertEquals("", wrong.sortedBy { it.length }.take(3).joinToString("\n\n") { it.take(3_000) })
        assertTrue("$asked cases", asked >= 2_000)
    }
}
