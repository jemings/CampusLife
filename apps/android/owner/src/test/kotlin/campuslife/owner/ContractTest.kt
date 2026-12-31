package campuslife.owner

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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

    /** Without it a keyword added where no fixture and no vector goes would stop the phone's writes, and no test. */
    @Test
    fun `every keyword of every schema a Mutation reaches is known`() {
        val seen = mutableSetOf<Schema>()
        val unknown = sortedSetOf<String>()

        fun walk(schema: Schema?) {
            val members = schema?.members ?: return
            if (!seen.add(schema)) return
            for ((keyword, value) in members) {
                if (!Contract.knows(keyword)) unknown += "$keyword in ${schema.file}"
                when (keyword) {
                    "\$ref" -> walk(Contract.resolve(value.text, schema.file))
                    "allOf", "anyOf", "oneOf", "prefixItems" -> schema.all(keyword).forEach(::walk)
                    "not", "if", "then", "else", "items", "additionalProperties", "propertyNames" -> walk(schema.sub(keyword))
                    "properties" -> value.jsonObject.keys.forEach { walk(schema.property(it)) }
                    // The schemas these name are asked for their columns alone, and are not judged as a whole.
                    "x-set-targets" -> for (target in value.jsonObject.values.map { it.jsonObject }) {
                        val columns = listOf(target.getValue("schema")) + target["fields"]?.jsonArray.orEmpty()
                        val closed = target["closed_fields"]?.let { Contract.resolve(it.text, schema.file) }
                        val views = closed?.members.orEmpty().values.map { Schema(it, closed!!.file) }
                        for (each in columns.map { Contract.resolve(it.text, schema.file) } + views) {
                            each["properties"]?.jsonObject?.keys?.forEach { walk(each.property(it)) }
                        }
                    }
                }
            }
        }
        walk(Contract.file("mutation/mutation.json"))

        assertTrue("${seen.size} schemas", seen.size > 500)
        assertEquals(emptySet<String>(), unknown)
    }

    @Test
    fun `a keyword nobody wrote a check for is no silent pass`() {
        val schema = Schema(Json.parseToJsonElement("""{"minimun":3}"""), "a.json")

        for (value in listOf("{}", "[]", "1")) {
            assertThrows(value, IllegalStateException::class.java) { Contract.judge(schema, Json.parseToJsonElement(value), Findings(emptyList(), mutableSetOf())) }
        }
    }

    @Test
    fun `every valid Mutation breaks nothing`() {
        val cases = cases("valid")
        assertTrue(cases.isNotEmpty())

        assertEquals(emptyMap<String, Any>(), cases.associate { it.name to violations(it) }.filterValues { it.isNotEmpty() })
    }
}
