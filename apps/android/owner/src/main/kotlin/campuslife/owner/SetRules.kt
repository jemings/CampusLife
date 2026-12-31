package campuslife.owner

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val FIELDS_PREFIX = "fields."

/**
 * The rules owner and set_type of a patch's set and an accept's edits (packages/api-contracts, set_rules.py): a key is a
 * column the user writes, and its values fit that column as input. An open enum then takes only the values it knows.
 */
internal object SetRules {
    /** Where a key of a set lands. A value fits it when it fits one of [places], and a `to` also the closed view of that place. */
    private class Column(val owner: String?, val isText: Boolean, val isRequired: Boolean, val places: List<Place>)

    private class Place(val schema: Schema, val closed: Schema?)

    /** One change to judge: [change] has to and from or from_hash, and stands at [at], its to at [toAt]. */
    private class Judged(val key: String, val change: JsonObject, val column: Column?, val at: Findings, val toAt: Findings)

    fun owner(schema: Schema, value: JsonElement, findings: Findings) {
        for (judged in judged(schema, value, findings)) if (judged.column != null && judged.column.owner != "user") judged.at.rule("owner")
    }

    fun type(schema: Schema, value: JsonElement, findings: Findings) {
        for (judged in judged(schema, value, findings)) {
            val column = judged.column
            if (column == null) {
                judged.at.rule(SET_TYPE)
                continue
            }
            val from = judged.change["from"]
            if (from != null && column.isText) judged.at.rule(SET_TYPE, "from")
            if ("from_hash" in judged.change && !column.isText) judged.at.rule(SET_TYPE, "from_hash")
            if (from != null && from !is JsonNull && !fits(column, from, asSent = false)) judged.at.rule(SET_TYPE, "from")
            val to = judged.change.getValue("to")
            if (if (to is JsonNull) column.isRequired else !fits(column, to, asSent = true)) judged.toAt.rule(SET_TYPE)
        }
    }

    private const val SET_TYPE = "set_type"

    /** Each change the schema itself takes. With x-set-edits the member is edits, and a fields.<key> of it waits for the Suggestion. */
    private fun judged(schema: Schema, value: JsonElement, findings: Findings): List<Judged> {
        val isEdits = schema["x-set-edits"] != null
        val member = if (isEdits) "edits" else "set"
        val mutation = value as? JsonObject ?: return emptyList()
        val changes = mutation[member] as? JsonObject ?: return emptyList()
        val targets = schema["x-set-targets"] as JsonObject
        val target = if (isEdits) targets.values.single() else mutation["entity"].textOrNull()?.let { targets[it] } ?: return emptyList()
        val memberSchema = checkNotNull(schema.property(member)) { "$member is a member" }
        return changes.filterKeys { !(isEdits && it.startsWith(FIELDS_PREFIX)) }
            .filter { (key, change) ->
                memberSchema.sub("propertyNames")!!.let { Contract.fits(it, JsonPrimitive(key)) } &&
                    memberSchema.sub("additionalProperties")?.let { Contract.fits(it, change) } != false
            }
            .map { (key, change) ->
                val at = findings.below(member, key)
                val column = columnOf(target as JsonObject, schema.file, key)
                if (isEdits) Judged(key, JsonObject(mapOf("to" to change)), column, at, at) else Judged(key, change as JsonObject, column, at, at.below("to"))
            }
    }

    /** null for a key that is no column of the entity. A patch does not say the kind, so fields.<key> is that of every kind that has it. */
    private fun columnOf(target: JsonObject, file: String, key: String): Column? {
        val entity = Contract.resolve(target.getValue("schema").text, file)
        if (!key.startsWith(FIELDS_PREFIX)) {
            val column = entity.property(key) ?: return null
            return Column(column["x-owner"]?.text, column["x-text"] != null, key in entity.required, listOf(Place(column, null)))
        }
        val name = key.removePrefix(FIELDS_PREFIX)
        val views = target["closed_fields"]?.let { Contract.resolve(it.text, file) }
        val closed = views?.members.orEmpty().values.associate { view -> Schema(view, views!!.file).let { it["\$ref"]!!.text to it.property(name) } }
        val kinds = (target["fields"] as? JsonArray).orEmpty().map { it.text to Contract.resolve(it.text, file) }.filter { it.second.property(name) != null }
        if (kinds.isEmpty()) return null
        return Column(
            owner = entity.property("fields")?.get("x-owner")?.text,
            isText = false,
            isRequired = kinds.all { (_, fields) -> name in fields.required },
            places = kinds.map { (ref, fields) -> Place(fields.property(name)!!, closed[ref]) },
        )
    }

    private val Schema.required: List<String> get() = (this["required"] as? JsonArray).orEmpty().map { it.text }

    private fun fits(column: Column, value: JsonElement, asSent: Boolean): Boolean =
        column.places.any { fitsAsInput(it.schema, value) && (!asSent || it.closed == null || fitsAsInput(it.closed, value)) }

    /** [value] fits, and every open enum it lands in knows it. */
    private fun fitsAsInput(schema: Schema, value: JsonElement): Boolean {
        if (!Contract.fits(schema, value)) return false
        if (schema.members == null) return true
        if (schema["x-open"] != null && (schema["examples"] as? JsonArray).orEmpty().none { sameValue(it, value) }) return false
        if (schema["\$ref"]?.let { fitsAsInput(Contract.resolve(it.text, schema.file), value) } == false) return false
        if (!schema.all("allOf").all { fitsAsInput(it, value) }) return false
        if (listOf("anyOf", "oneOf").any { keyword -> schema[keyword] != null && schema.all(keyword).none { fitsAsInput(it, value) } }) return false
        return parts(schema, value).all { (part, member) -> fitsAsInput(part, member) }
    }

    /** Each member or element of [value] with the subschema that is for it. */
    private fun parts(schema: Schema, value: JsonElement): List<Pair<Schema, JsonElement>> = when (value) {
        is JsonObject -> value.mapNotNull { (name, member) -> (schema.property(name) ?: schema.sub("additionalProperties"))?.let { it to member } }
        is JsonArray -> schema.all("prefixItems").let { first ->
            first.zip(value) + schema.sub("items")?.let { items -> value.drop(first.size).map { items to it } }.orEmpty()
        }
        is JsonPrimitive -> emptyList()
    }
}
