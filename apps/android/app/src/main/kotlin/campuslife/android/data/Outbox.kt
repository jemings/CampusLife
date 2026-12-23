package campuslife.android.data

import campuslife.wire.AcceptSuggestion
import campuslife.wire.AdoptLayer
import campuslife.wire.CommitCapture
import campuslife.wire.CreateItem
import campuslife.wire.CreateRecall
import campuslife.wire.CreateRelation
import campuslife.wire.CreateTag
import campuslife.wire.Delete
import campuslife.wire.DismissSuggestion
import campuslife.wire.EntityName
import campuslife.wire.MutableEntity
import campuslife.wire.Mutation
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.ResolveConflict
import campuslife.wire.ResolveLayer
import campuslife.wire.Restore
import campuslife.wire.SaveLayer
import campuslife.wire.wireJson
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Queues [mutation] behind every Mutation made before it. */
internal fun CampusLifeDatabase.enqueue(mutation: Mutation, state: TransferState) {
    val body = wireJson.encodeToJsonElement(MutationSerializer, mutation).jsonObject
    val (entity, id) = target(mutation)
    outbox().add(
        OutboxRow(
            mutationId = mutation.mutationId,
            op = body.getValue("op").jsonPrimitive.content,
            entity = entity,
            entityId = id,
            body = body.toString(),
            state = state.column,
        ),
    )
}

/**
 * Puts a new capture.commit, without the Attachments of the Blobs in [gone], in the place of the one in [row], and has
 * its Capture forget them (#218 decision 7). It is the same row, so one commit is left wherever the process dies; the
 * mutation_id is new, as a Hub remembers its answer to the old one.
 */
internal fun CampusLifeDatabase.replaceCommit(row: OutboxRow, gone: Set<String>, state: TransferState) {
    val old = wireJson.decodeFromString(MutationSerializer, row.body)
    check(old is CommitCapture) { "the Mutation ${row.mutationId} is no capture.commit" }
    val left = old.capture.attachments.filterNot { it.blobSha256 in gone }
    val commit = CommitCapture(UUID.randomUUID().toString(), old.capture.copy(attachments = left))
    outbox().replace(row.seq, commit.mutationId, wireJson.encodeToString(MutationSerializer, commit), state.column)
    for (sha256 in gone) captures().removeAttachments(row.entityId, sha256)
}

/**
 * Sends the Mutation of a rejected [row] again, in its old place and under a new mutation_id, as a Hub remembers its
 * refusal of the old one (#253). It goes as one never answered; only that a Hub took a commit before stays.
 */
internal fun CampusLifeDatabase.sendAgain(row: OutboxRow, state: TransferState) {
    val id = if (Mutant.of("S8")) row.mutationId else UUID.randomUUID().toString()
    val body = JsonObject(wireJson.parseToJsonElement(row.body).jsonObject + ("mutation_id" to JsonPrimitive(id)))
    outbox().remove(row.seq)
    outbox().add(
        row.copy(
            seq = if (Mutant.of("S14")) 0 else row.seq,
            mutationId = id,
            body = body.toString(),
            state = state.column,
            result = null,
            answeredAtMs = row.answeredAtMs.takeIf { Mutant.of("S3") || (!Mutant.of("S4") && row.wasTakenBeforeItsRefusal()) },
            retries = if (Mutant.of("S21")) row.retries else 0,
        ),
    )
}

/**
 * Moves every held capture.commit on: to rejected when a Blob of it has no row left, since its copy is
 * lost; to pending when its Blobs are all stored (decision 6).
 */
internal fun CampusLifeDatabase.settleHeldCommits() {
    for (row in outbox().heldWithLostBlob()) {
        outbox().move(row.seq, TransferState.HELD.after(OutboxEvent.BLOB_LOST).column)
    }
    for (row in outbox().heldWithEveryBlobStored()) {
        outbox().move(row.seq, TransferState.HELD.after(OutboxEvent.BLOBS_STORED).column)
    }
}

/** The result that decided a Mutation: for a duplicate, the one the Hub decided when the Mutation first reached it. */
internal fun MutationResult.decided(): MutationResult =
    if (result == MutationOutcome.DUPLICATE) original ?: this else this

/**
 * The member the device adds to the refusal it keeps of a capture.commit that a Hub took before it: the refusal writes
 * answered_at_ms, which said so until then (#218 decision 7).
 */
private const val TAKEN_BEFORE = "taken_before"

/** The text of the refusal [result] this row keeps. */
internal fun OutboxRow.refusal(result: MutationResult): String {
    val members = wireJson.encodeToJsonElement(MutationResult.serializer(), result).jsonObject
    val taken = (Mutant.of("S20") || op == "capture.commit") && (Mutant.of("S5") || answeredAtMs != null)
    return (if (taken) JsonObject(members + (TAKEN_BEFORE to JsonPrimitive(true))) else members).toString()
}

/**
 * Whether a Hub took this refused capture.commit before it was refused. One that an earlier build left refused does not
 * tell, and counts as one no Hub took.
 */
private fun OutboxRow.wasTakenBeforeItsRefusal(): Boolean =
    result?.let { wireJson.parseToJsonElement(it) as? JsonObject }?.get(TAKEN_BEFORE) == JsonPrimitive(true)

/**
 * The rows, by "entity:id", that the Hub looks up before it takes a Mutation which goes again once they are back (#253):
 * a capture.commit's links and both ends of a Relation. Empty for every other Mutation: a refused one stays for the user.
 */
internal val Mutation.targets: List<String>
    get() = when (this) {
        is CommitCapture -> capture.links.take(if (Mutant.of("S16")) 1 else Int.MAX_VALUE).map { it.to }
        is CreateRelation -> if (Mutant.of("S18")) listOf(data.to) else listOf(data.from, data.to)
        is CreateRecall -> if (Mutant.of("S17")) listOf("item:${data.itemId}") else emptyList()
        else -> emptyList()
    }

private fun target(mutation: Mutation): Pair<String, String> = when (mutation) {
    is CommitCapture -> EntityName.CAPTURE.value to mutation.capture.id
    is CreateItem -> EntityName.ITEM.value to mutation.id
    is CreateRelation -> EntityName.RELATION.value to mutation.id
    is CreateTag -> EntityName.TAG.value to mutation.id
    is CreateRecall -> EntityName.RECALL.value to mutation.id
    is Patch -> mutation.entity.wireName() to mutation.id
    is Delete -> mutation.entity.wireName() to mutation.id
    is Restore -> mutation.entity.wireName() to mutation.id
    is AcceptSuggestion -> EntityName.SUGGESTION.value to mutation.suggestionId
    is DismissSuggestion -> EntityName.SUGGESTION.value to mutation.suggestionId
    is ResolveConflict -> EntityName.CONFLICT_RECORD.value to mutation.conflictRecordId
    is SaveLayer -> EntityName.ANNOTATION_LAYER.value to mutation.layer.id
    is AdoptLayer -> EntityName.ANNOTATION_LAYER.value to mutation.id
    is ResolveLayer -> EntityName.ANNOTATION_LAYER.value to mutation.siblingId
}

internal fun MutableEntity.wireName(): String =
    wireJson.encodeToJsonElement(MutableEntity.serializer(), this).jsonPrimitive.content
