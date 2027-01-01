package campuslife.android.search

import campuslife.android.data.CachedRow
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every member of an Item that the schemas leave to whatever is typed is searched. The members are read off the schemas, so one
 * added to them is looked for here at once.
 */
class FreeTextTest {
    private val schemas = File(System.getProperty("campuslife.contract.schemas")!!)

    @Test
    fun `every free text of every kind of Item is searched`() {
        val kinds = File(schemas, "item/fields").list()!!.map { it.removeSuffix(".json") }.sorted()
        val common = freeIn(File(schemas, "item/item.json"), read(File(schemas, "item/item.json")))
        val members = kinds.flatMap { kind ->
            val file = File(schemas, "item/fields/$kind.json")
            common.map { kind to it } + freeIn(file, read(file)).map { kind to listOf("fields") + it }
        }
        assertTrue("the walk found nothing to speak of: $members", members.size > 2 * kinds.size + 8)

        val missed = members.filterNot { (kind, path) ->
            val row = CachedRow("item", "id", 1, item(kind, path).toString())
            IndexReader().read(listOf(row)).find(listOf("찾을말")).isNotEmpty()
        }

        assertEquals(emptyList<Any>(), missed)
    }

    /** An Item of [kind] with the word at [path], where an array is on the way one element of it. */
    private fun item(kind: String, path: List<String>): JsonObject {
        fun at(rest: List<String>): JsonElement = when {
            rest.isEmpty() -> JsonPrimitive("찾을말")
            rest.first() == EACH -> JsonArray(listOf(at(rest.drop(1))))
            else -> JsonObject(mapOf(rest.first() to at(rest.drop(1))))
        }
        val own = mapOf("kind" to JsonPrimitive(kind), "title" to JsonPrimitive("제목"), "fields" to JsonObject(emptyMap()))
        return JsonObject(own + at(path).jsonObject)
    }

    /** The paths under [schema], which is in [file], of every string that no pattern, list or format holds to a form. */
    private fun freeIn(file: File, schema: JsonObject): List<List<String>> {
        val (at, node) = followed(file, schema)
        if (listOf("pattern", "enum", "const", "format").any(node::containsKey)) return emptyList()
        if (node["type"]?.jsonPrimitive?.content == "string") return listOf(emptyList())
        val items = (node["items"] as? JsonObject)?.let { freeIn(at, it).map { path -> listOf(EACH) + path } }.orEmpty()
        val members = (node["properties"] as? JsonObject).orEmpty()
            // The evidence of what was made of an Artifact, which no one types.
            .filterKeys { it != "refs" }
            .flatMap { (name, member) -> freeIn(at, member.jsonObject).map { path -> listOf(name) + path } }
        return items + members
    }

    /** [schema] with the schemas its $ref leads to in its place, and the file the last of them is in. */
    private fun followed(file: File, schema: JsonObject): Pair<File, JsonObject> {
        val ref = schema["\$ref"]?.jsonPrimitive?.content ?: return file to schema
        val path = ref.substringBefore('#')
        val target = if (path.isEmpty()) file else File(file.parentFile, path).normalize()
        val pointer = ref.substringAfter('#', "").split('/').filter { it.isNotEmpty() }
        val found = pointer.fold(read(target)) { node, step -> node.getValue(step).jsonObject }
        val (at, node) = followed(target, found)
        return at to JsonObject(node + (schema - "\$ref"))
    }

    private fun read(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject

    private companion object {
        const val EACH = "[]"
    }
}
