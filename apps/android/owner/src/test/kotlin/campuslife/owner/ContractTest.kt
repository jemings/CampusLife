package campuslife.owner

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The contract's fixtures of a Mutation, against the validator that stands where the Hub's does. */
class ContractTest {
    private val fixtures = File(checkNotNull(System.getProperty("campuslife.contract.fixtures")) { "the build sets campuslife.contract.fixtures" })

    private fun cases(kind: String): List<File> =
        fixtures.resolve("$kind/mutation/mutation").listFiles().orEmpty().filter { !it.name.endsWith(".expect.json") }.sorted()

    private fun violations(file: File): Set<Violation> = Contract.violations("mutation/mutation", checkNotNull(readJson(file.readText())) { "$file is JSON" })

    @Test
    fun `every invalid Mutation breaks what its expect file says and nothing else`() {
        val cases = cases("invalid")
        assertTrue(cases.isNotEmpty())

        val wrong = cases.associate { file ->
            val expected = Json.parseToJsonElement(file.resolveSibling("${file.nameWithoutExtension}.expect.json").readText()).jsonArray.map { it.jsonObject }.map {
                val rule = it["rule"]
                Violation(it.getValue("path").jsonPrimitive.content, (rule ?: it.getValue("keyword")).jsonPrimitive.content, rule != null)
            }.toSet()
            file.name to (expected to violations(file))
        }.filterValues { (expected, found) -> expected != found }

        assertEquals("", wrong.entries.joinToString("\n") { "${it.key}: ${it.value.second}, not ${it.value.first}" })
    }

    @Test
    fun `every valid Mutation breaks nothing`() {
        val cases = cases("valid")
        assertTrue(cases.isNotEmpty())

        assertEquals(emptyMap<String, Any>(), cases.associate { it.name to violations(it) }.filterValues { it.isNotEmpty() })
    }
}
