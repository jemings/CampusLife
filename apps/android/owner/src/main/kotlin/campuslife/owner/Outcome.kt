package campuslife.owner

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Why a Mutation is rejected (mutation/result). */
internal enum class Reason(val wire: String) {
    ID_REUSE("id_reuse"),
    NOT_CANONICAL("not_canonical"),
    OWNER("owner"),
    SCHEMA("schema"),
    DELETED("deleted"),
    LINK_TARGET_MISSING("link_target_missing"),
    UNSUPPORTED_ENTITY("unsupported_entity"),
}

/** What was decided about one Mutation; duplicate and not_attempted are said without a decision. */
internal sealed interface Outcome {
    /** [fields] are the keys of a set, null for an op without one. */
    data class Applied(val fields: List<String>? = null) : Outcome

    data class Conflict(val applied: List<String>, val conflicted: List<String>, val records: List<String>) : Outcome

    data class Rejected(val reason: Reason, val records: List<String> = emptyList()) : Outcome

    data class Retry(val missingBlobs: List<String>) : Outcome
}

internal fun Outcome.toResult(mutationId: String): JsonObject = when (this) {
    is Outcome.Applied -> resultOf(mutationId, "applied", *listOfNotNull(fields?.let { "applied_fields" to texts(it) }).toTypedArray())
    is Outcome.Conflict ->
        resultOf(mutationId, "conflict", "applied_fields" to texts(applied), "conflicted_fields" to texts(conflicted), *recordIds(records))
    is Outcome.Rejected -> resultOf(mutationId, "rejected", "reason" to JsonPrimitive(reason.wire), *recordIds(records))
    is Outcome.Retry -> resultOf(mutationId, "retry", "missing_blobs" to texts(missingBlobs))
}

internal fun resultOf(mutationId: String, result: String, vararg members: Pair<String, JsonElement>): JsonObject =
    JsonObject(linkedMapOf<String, JsonElement>("mutation_id" to JsonPrimitive(mutationId), "result" to JsonPrimitive(result), *members))

private fun texts(values: List<String>): JsonArray = JsonArray(values.map(::JsonPrimitive))

private fun recordIds(records: List<String>): Array<Pair<String, JsonElement>> =
    if (records.isEmpty()) emptyArray() else arrayOf("conflict_record_ids" to texts(records))
