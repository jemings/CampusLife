package campuslife.owner

import campuslife.wire.isUuid
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A Mutation no result can describe: it is not a JSON object, or has no UUIDv4 mutation_id. */
class UnreadableMutation(message: String) : IllegalArgumentException(message)

/** An op of the contract the owner does not apply yet: suggestion.* (#315) and layer.* (#316). */
class UnsupportedOp(op: String) : IllegalArgumentException("the owner does not apply $op yet")

/** What [Owner.purge] or [Owner.purgeCapture] did. */
sealed interface Purge {
    /**
     * The rows are gone. [removedBlobs] are the Blobs no row names any more: the caller writes them down in the transaction and
     * deletes their files after it. If the process dies in between, what was written down says which are still to go.
     */
    data class Purged(val removedBlobs: List<String>) : Purge

    /** Nothing was written, and no file may go. */
    data class Refused(val why: Why) : Purge

    enum class Why {
        /** The owner has no Attachment of the Blob and no file of it, or no row of the Capture. */
        NOTHING_HELD,

        /** An Item chosen to go was not written from the Blob, or is not there. */
        ITEM_NOT_REACHED,

        /** An Artifact or a layer names the Blob, or an Artifact the Capture. This module cannot take one yet (#315, #316), and what it names stays. */
        STILL_NAMED,
    }
}

/**
 * The device that owns the data (D50): the only writer of user data (D1). It answers as the Windows Hub program's applier
 * does; packages/api-contracts/owner/vectors shows its rules.
 *
 * What it does not know itself comes from the caller. [now] is the clock. [holdsFile] says whether the file of a Blob is
 * there. It is asked within a transaction, so it only looks. The caller keeps the file of a Blob from being
 * deleted between that question and the end of the transaction: what deletes the files of a purge and [apply] take
 * turns. No new id is needed: a ConflictRecord has the mutation_id of its Mutation.
 *
 * [typeOf] is what the file of an Attachment is, its detected_mime (as [mediaType] says), or null when that cannot be told. It is
 * asked once, as the row is made, and a Capture is taken whatever it says.
 */
class Owner(
    private val store: OwnerStore,
    private val now: () -> Instant,
    private val holdsFile: (sha256: String) -> Boolean,
    private val typeOf: (sha256: String, originalFilename: String?, declaredMime: String?) -> String? = { _, _, _ -> null },
) {
    /**
     * One result (mutation/result) for each Mutation, in order, each in a transaction of its own; after the first retry the
     * rest are not_attempted. [device] is the device that sent them. Every answer but these two is stored with the Mutation, and
     * a Mutation answered before gets duplicate.
     *
     * What the store, [holdsFile] or [typeOf] throws goes on to the caller and ends the batch. The Mutations before that one are applied and
     * their answers stored, though the caller did not get them: sent again they say duplicate, with the first answer.
     *
     * @throws UnreadableMutation or [UnsupportedOp] before anything is written
     */
    fun apply(batch: List<String>, device: String): List<String> {
        val mutations = batch.map(::readable)
        val results = mutableListOf<JsonObject>()
        for (mutation in mutations) {
            results += if (results.lastOrNull()?.outcome in STOPPING) {
                resultOf(mutation.id, "not_attempted")
            } else {
                store.transaction { tables -> Applier(Rows(tables), now(), device, holdsFile, typeOf).apply(mutation) }
            }
        }
        return results.map(JsonObject::toString)
    }

    /**
     * Removes every trace of a Blob: its Attachments, the Relations of what goes, its row in the tables of a transfer, and the
     * content of what goes in the Outbox. The Items written from it stay and are marked, but for those of [itemIds], which
     * the user chose to have go with it.
     */
    fun purge(sha256: String, itemIds: Set<String> = emptySet()): Purge =
        store.transaction { tables -> purge(Rows(tables), sha256, itemIds, instantText(now()), holdsFile(sha256)) }

    /**
     * Removes every trace of a Capture (D55): what the user typed or shared in it, its Attachments, the Blobs no other Capture holds,
     * each as [purge] removes one, and the Relations of what goes. The Items made from it stay, and those that cite it as a
     * recording or cite one of its Blobs that went are marked. The same commit sent again brings nothing back.
     */
    fun purgeCapture(id: String): Purge = store.transaction { tables -> purgeCapture(Rows(tables), id, instantText(now())) }

    /**
     * Lets go of every Item that was in the trash for more than thirty days, and returns the ids of those that went. Each goes in
     * a transaction of its own, which alone judges whether it goes, so a look that stops partway leaves whole Items behind.
     *
     * [now] may have been set wrong, and what goes here is gone for good. So the caller names in [writtenUpTo] the last rev it knows
     * to be thirty days old by something other than that clock: an Item written after it, which a delete is, stays.
     */
    fun expireTrash(writtenUpTo: Long): List<String> {
        val end = TrashEnd.after30Days(now(), writtenUpTo)
        return store.transaction { tables -> end.due(Rows(tables)) }
            .filter { item -> store.transaction { tables -> end.expire(Rows(tables), item) } }
            .map(Ref::id)
    }

    /**
     * Lets go now of those of [itemIds] that are in the trash, as the user says: no clock is asked, and all go in one transaction.
     * Returns the ids of those that went. One with an open ConflictRecord stays, as at the end of the thirty days.
     */
    fun letGo(itemIds: Set<String>): List<String> = store.transaction { tables ->
        byId(itemIds.map { Ref(Entity.ITEM, it) }).filter { TrashEnd.NOW.expire(Rows(tables), it) }.map(Ref::id)
    }

    private fun readable(body: String): SentMutation {
        val json = readJsonObject(body) ?: throw UnreadableMutation("a Mutation is a JSON object")
        val id = json["mutation_id"].textOrNull()?.takeIf(::isUuid) ?: throw UnreadableMutation("a Mutation has a UUIDv4 mutation_id")
        json["op"].textOrNull()?.takeIf { it in NOT_APPLIED }?.let { throw UnsupportedOp(it) }
        return SentMutation(id, json, body)
    }

    private companion object {
        val STOPPING = setOf("retry", "not_attempted")
        val NOT_APPLIED = setOf("suggestion.accept", "suggestion.dismiss", "layer.save", "layer.adopt", "layer.resolve")

        val JsonObject.outcome: String get() = getValue("result").jsonPrimitive.content
    }
}

/** A Mutation as it was sent: [body] is the text, [json] what it says. Nothing of it is checked but the [id]. */
internal class SentMutation(val id: String, val json: JsonObject, val body: String)
