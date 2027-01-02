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

    private fun cases(kind: String, of: String = "mutation/mutation"): List<File> =
        fixtures.resolve("$kind/$of").listFiles().orEmpty().filter { !it.name.endsWith(".expect.json") }.sorted()

    private fun violations(file: File, of: String = "mutation/mutation"): Set<Violation> = Contract.violations(of, checkNotNull(readJson(file.readText())) { "$file is JSON" })

    @Test
    fun `every invalid Mutation breaks what its expect file says and nothing else`() = breaks("mutation/mutation")

    /** What a backup's row holds of each of these is judged by its schema. */
    @Test
    fun `every invalid row of an entity breaks what its expect file says, and every valid one nothing`() {
        for (of in ROWS) {
            breaks(of)
            assertEquals(of, emptyMap<String, Any>(), cases("valid", of).associate { it.name to violations(it, of) }.filterValues { it.isNotEmpty() })
        }
    }

    private fun breaks(of: String) {
        val cases = cases("invalid", of)
        assertTrue(of, cases.isNotEmpty())

        val wrong = cases.associate { file ->
            val expected = Json.parseToJsonElement(file.resolveSibling("${file.nameWithoutExtension}.expect.json").readText()).jsonArray.map { it.jsonObject }.map {
                val rule = it["rule"]
                Violation(it.getValue("path").jsonPrimitive.content, (rule ?: it.getValue("keyword")).jsonPrimitive.content, rule != null)
            }.toSet()
            file.name to (expected to violations(file, of))
        }.filterValues { (expected, found) -> expected != found }

        assertEquals(of, "", wrong.entries.joinToString("\n") { "${it.key}: ${it.value.second}, not ${it.value.first}" })
    }

    /** Without it a keyword added where no fixture and no vector goes would stop the phone's writes, and no test. */
    @Test
    fun `every keyword of every schema a Mutation or a row of a backup reaches is known`() {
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
                    "dependentSchemas" -> value.jsonObject.values.forEach { walk(Schema(it, schema.file)) }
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
        for (root in listOf("mutation/mutation.json", "backup/row.json", "backup/manifest.json")) walk(Contract.file(root))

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

    private companion object {
        /** The schemas that sync/changes_page.json holds the data of a row to. */
        val ROWS = listOf(
            "annotation_layer/annotation_layer", "artifact/artifact", "capture/attachment", "capture/capture", "conflict_record/conflict_record", "item/item", "recall/recall",
            "relation/relation", "suggestion/suggestion", "tag/tag",
        )
    }
}
