package campuslife.owner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val CONTENT = setOf("data", "set", "capture")

/**
 * The answered Mutations that hold content of what is gone (D50, owner/owner.sql), a line each: none in any state an owner
 * leaves behind. It reads the whole state and shares nothing with the module.
 */
fun contentOfWhatIsGone(state: OwnerState): List<String> {
    val gone = state.tombstones.map { "${it.ref}" }.toSet()
    val there = state.rows.map { "${it.ref}" }.toSet()
    val targets = state.rows.filter { it.ref.entity == Entity.CONFLICT_RECORD }.associate { "${it.ref}" to parsed(it.data).text("entity_ref") }
    return state.answered.filter { answered ->
        val mutation = parsed(answered.body)
        val capture = mutation["capture"] as? JsonObject
        val ids = listOf(mutation.text("id"), capture?.text("id")) + (capture?.get("attachments") as? JsonArray).orEmpty().map { (it as? JsonObject)?.text("id") }
        val record = mutation.text("conflict_record_id")?.let { "conflict_record:$it" }
        val isGone = ids.any { id -> listOf("item", "capture", "attachment").any { "$it:$id" in gone } } || record != null && targets[record] !in there
        isGone && CONTENT.any { it in mutation }
    }.map { "${it.mutationId} of ${it.op} ${it.entity} holds content: ${it.body}" }
}

private fun parsed(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

private fun JsonObject.text(member: String): String? = (this[member] as JsonElement?).let { it as? JsonPrimitive }?.takeIf { it.isString }?.content
