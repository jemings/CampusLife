package campuslife.android.data

import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.wireJson
import kotlinx.serialization.json.jsonPrimitive

/** The result that decided a Mutation: for a duplicate, the one decided when it was first applied. */
internal fun MutationResult.decided(): MutationResult =
    if (result == MutationOutcome.DUPLICATE) original ?: this else this

/** Another value of [key] was kept: a conflict that names it, or that wrote only other keys. */
internal fun MutationResult.lost(key: String): Boolean =
    result == MutationOutcome.CONFLICT && (conflictedFields?.contains(key) ?: (appliedFields?.contains(key) != true))

internal fun MutableEntity.wireName(): String =
    wireJson.encodeToJsonElement(MutableEntity.serializer(), this).jsonPrimitive.content
