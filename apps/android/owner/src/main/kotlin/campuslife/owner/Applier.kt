package campuslife.owner

import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val INSTANT = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

/** common/instant: UTC, to the millisecond. */
internal fun instantText(moment: Instant): String = INSTANT.format(moment)

/** Applies one Mutation within one transaction, at [now], sent by [device]. */
internal class Applier(
    private val rows: Rows,
    private val now: Instant,
    private val device: String,
    private val holdsFile: (String) -> Boolean,
    private val typeOf: (String, String?, String?) -> String?,
) {
    fun apply(mutation: SentMutation): JsonObject {
        rows.tables.answer(mutation.id)?.let { return resultOf(mutation.id, "duplicate", "original" to rowJson(it)) }
        val outcome = decide(mutation.id, checked(mutation.json))
        val result = outcome.toResult(mutation.id)
        if (outcome !is Outcome.Retry) rows.remember(mutation, result)
        return result
    }

    private fun decide(mutationId: String, mutation: CheckedMutation): Outcome = when (mutation) {
        is CheckedMutation.Refused -> Outcome.Rejected(mutation.reason)
        is CheckedMutation.Commit -> commit(mutation.capture)
        is CheckedMutation.Create -> create(mutation.ref, mutation.data)
        is CheckedMutation.Patch -> patch(mutationId, mutation.ref, mutation.set)
        is CheckedMutation.Delete -> delete(mutation.ref)
        is CheckedMutation.Restore -> restore(mutation.ref)
        is CheckedMutation.Resolve -> resolve(mutationId, mutation)
    }

    /** The answer to a create of an id that was created before: the same content is applied, without a write; null for a new id (D4). */
    private fun createdBefore(ref: Ref, content: JsonObject): Outcome? = rows.tables.createdContent(ref)?.let { first ->
        if (first == contentSha256(content)) Outcome.Applied() else Outcome.Rejected(Reason.ID_REUSE)
    }

    private fun createFirst(ref: Ref, content: JsonObject, row: JsonObject): Outcome {
        rows.write(ref, row)
        rows.tables.rememberCreated(ref, contentSha256(content))
        return Outcome.Applied()
    }

    /** An Item in the trash is there; a tombstone is not. */
    private fun exists(ref: String): Boolean =
        if (ref.startsWith(BLOB)) holdsFile(ref.removePrefix(BLOB)) else Ref.parse(ref)?.let { rows.tables.row(it) } != null

    /** Every check comes before the first write. */
    private fun commit(capture: CommittedCapture): Outcome {
        createdBefore(capture.ref, capture.json)?.let { return it }
        val attachments = capture.attachments.map { Ref(Entity.ATTACHMENT, it.getValue("id").text) to it }
        if (attachments.distinctBy { it.first }.size != attachments.size) return Outcome.Rejected(Reason.SCHEMA)
        if (attachments.any { (ref, _) -> rows.tables.row(ref) != null }) return Outcome.Rejected(Reason.ID_REUSE)
        val missing = capture.attachments.map { it.getValue("blob_sha256").text }.distinct().filterNot(holdsFile).sorted()
        if (missing.isNotEmpty()) return Outcome.Retry(missing)
        if (!capture.links.all { exists(it.getValue("to").text) }) return Outcome.Rejected(Reason.LINK_TARGET_MISSING)

        rows.write(capture.ref, capture.row(device))
        for ((ref, attachment) in attachments) rows.write(ref, attachmentRow(attachment, capture.ref.id))
        val sources = attachments.map { it.first }.ifEmpty { listOf(capture.ref) }
        val relations = capture.links.flatMap { link ->
            sources.map { relation(it.toString(), link.getValue("type").text, link.getValue("to").text) }
        }
        for ((ref, relation) in relations.distinctBy { it.first }) rows.write(ref, relation)
        rows.tables.rememberCreated(capture.ref, contentSha256(capture.json))
        return Outcome.Applied()
    }

    /** The members of an Attachment that are the owner's to fill in (common/attachment, x-owner). */
    private fun attachmentRow(sent: JsonObject, capture: String): JsonObject {
        val type = typeOf(sent.getValue("blob_sha256").text, sent["original_filename"].textOrNull(), sent["declared_mime"].textOrNull())
        return JsonObject(sent + listOfNotNull("capture_id" to JsonPrimitive(capture), type?.let { "detected_mime" to JsonPrimitive(it) }))
    }

    private fun relation(from: String, type: String, to: String): Pair<Ref, JsonObject> {
        val id = "$from|$type|$to"
        return Ref(Entity.RELATION, id) to
            JsonObject(mapOf("id" to JsonPrimitive(id), "from" to JsonPrimitive(from), "type" to JsonPrimitive(type), "to" to JsonPrimitive(to)))
    }

    private fun create(ref: Ref, data: JsonObject): Outcome = when (ref.entity) {
        Entity.ITEM -> createItem(ref, data)
        Entity.TAG -> createdBefore(ref, data) ?: createFirst(ref, data, rowOf(ref, data))
        Entity.RELATION -> createRelation(ref, data)
        Entity.RECALL -> createRecall(ref, data)
        else -> error("the contract has no create of a ${ref.entity.wire}")
    }

    private fun rowOf(ref: Ref, data: JsonObject): JsonObject = JsonObject(data + ("id" to JsonPrimitive(ref.id)))

    /** One written from an Artifact a purge took arrives marked, as the purge would have marked it (U2). */
    private fun createItem(ref: Ref, data: JsonObject): Outcome {
        if (data.getValue("kind").text !in ITEM_KINDS) return Outcome.Rejected(Reason.SCHEMA)
        if (ITEM_TEXTS.any { hasCarriageReturn(data[it]) }) return Outcome.Rejected(Reason.NOT_CANONICAL)
        val row = rowOf(ref, data) + ("schema_version" to JsonPrimitive(SCHEMA_VERSION))
        val purged = Sources.of(data).artifacts.mapNotNull { rows.tables.tombstone(it)?.purgedAt }.maxOrNull()
        return createdBefore(ref, data) ?: createFirst(ref, data, JsonObject(if (purged == null) row else row + (EVIDENCE_PURGED_AT to JsonPrimitive(purged))))
    }

    /** A Relation is its ends, so it is created again after it was deleted (D18). */
    private fun createRelation(ref: Ref, data: JsonObject): Outcome {
        if (!exists(data.getValue("from").text) || !exists(data.getValue("to").text)) return Outcome.Rejected(Reason.LINK_TARGET_MISSING)
        if (rows.tables.row(ref) == null) rows.write(ref, rowOf(ref, data))
        return Outcome.Applied()
    }

    /** A card in the trash takes recalls, as it may come back. A recall dated far ahead would keep its card from being due (#66). */
    private fun createRecall(ref: Ref, data: JsonObject): Outcome {
        createdBefore(ref, data)?.let { return it }
        val card = rows.get(Ref(Entity.ITEM, data.getValue("item_id").text))
        if (card?.get("kind").textOrNull() != "flashcard") return Outcome.Rejected(Reason.LINK_TARGET_MISSING)
        if (Instant.parse(data.getValue("at").text) > now + RECALL_CLOCK_LEAD) return Outcome.Rejected(Reason.SCHEMA)
        return createFirst(ref, data, rowOf(ref, data))
    }

    /** The row a patch may change: neither gone nor in the trash. */
    private fun live(ref: Ref): JsonObject? = rows.get(ref)?.takeIf { DELETED_AT !in it }

    /**
     * What a patch sends to a row that is not live is kept in a ConflictRecord (D24), but not for a row a purge took: the user
     * destroyed it, and its text does not come back.
     */
    private fun patch(mutationId: String, ref: Ref, set: ChangeSet): Outcome {
        if (ref.entity !in PATCHABLE) return Outcome.Rejected(Reason.UNSUPPORTED_ENTITY)
        if (!set.changes.values.all { it.isCanonical }) return Outcome.Rejected(Reason.NOT_CANONICAL)
        val row = live(ref)
        return when {
            row != null -> compareAndSet(mutationId, ref, row, set)
            rows.tables.tombstone(ref)?.purgedAt != null -> Outcome.Rejected(Reason.DELETED)
            else -> Outcome.Rejected(Reason.DELETED, keep(mutationId, ref, set, set.changes.keys))
        }
    }

    /**
     * Key by key (D18): a key wins when the row still holds what the user saw, or already what the key is to be. The rest is
     * kept in a ConflictRecord. When every key won, a row no client could create is the client's mistake: schema. When one
     * lost, what would leave such a row without it is held back too.
     */
    private fun compareAndSet(mutationId: String, ref: Ref, row: JsonObject, set: ChangeSet): Outcome {
        val lost = set.changes.filter { (key, change) -> valueOf(row, key).let { !sameValue(it, change.to) && !change.saw(it) } }.keys
        val written = if (lost.isEmpty()) {
            if (!staysCreatable(mutationId, ref, withChanges(row, set, set.changes.keys))) return Outcome.Rejected(Reason.SCHEMA)
            set.changes.keys
        } else {
            unitsOf(set.changes.keys)
                .filter { unit -> unit.none { it in lost } && staysCreatable(mutationId, ref, withChanges(row, set, unit)) }
                .flatten().toSet()
        }
        val changed = withChanges(row, set, written)
        if (!sameValue(changed, row)) rows.write(ref, changed)
        val (applied, conflicted) = set.changes.keys.partition { it in written }
        return if (conflicted.isEmpty()) Outcome.Applied(applied) else Outcome.Conflict(applied, conflicted, keep(mutationId, ref, set, conflicted))
    }

    private fun staysCreatable(mutationId: String, ref: Ref, row: JsonObject): Boolean = ref.entity != Entity.ITEM || couldBeCreated(row, mutationId)

    private fun withChanges(row: JsonObject, set: ChangeSet, keys: Collection<String>): JsonObject =
        keys.fold(row) { changed, key -> withValue(changed, key, set.changes.getValue(key).to) }

    /** The keys as they are written or held back: the dates of an Item together, as one alone would not fit the others; any other key alone. */
    private fun unitsOf(keys: Set<String>): List<List<String>> {
        val (dates, others) = keys.partition { it in DATE_KEYS }
        return listOf(dates).filter { it.isNotEmpty() } + others.map(::listOf)
    }

    /**
     * Keeps these keys of [set] in the one ConflictRecord a Mutation has for good, whose id is the Mutation's. One it has already,
     * from when it was judged before its answer was forgotten, stays as it is.
     */
    private fun keep(mutationId: String, target: Ref, set: ChangeSet, keys: Collection<String>): List<String> {
        val record = Ref(Entity.CONFLICT_RECORD, mutationId)
        if (rows.tables.tombstone(record) != null) return emptyList()
        if (rows.tables.row(record) == null) {
            rows.write(record, JsonObject(mapOf("id" to JsonPrimitive(mutationId), "entity_ref" to JsonPrimitive("$target"), "set" to set.only(keys))))
        }
        return listOf(mutationId)
    }

    /** The set first, when there is one, then the record. A set that is refused resolves nothing (D24). */
    private fun resolve(mutationId: String, mutation: CheckedMutation.Resolve): Outcome {
        val record = rows.get(mutation.record) ?: return Outcome.Rejected(Reason.DELETED)
        val target = targetOf(record)
        if (target.entity != mutation.entity) return Outcome.Rejected(Reason.SCHEMA)
        val outcome = mutation.set?.let { patchResolving(mutationId, target, it) } ?: Outcome.Applied()
        if (outcome !is Outcome.Rejected && "set" in record) {
            val resolved = mapOf("at" to JsonPrimitive(instantText(now)), "mutation_id" to JsonPrimitive(mutationId))
            rows.write(mutation.record, JsonObject(record - "set" + ("resolved" to JsonObject(resolved))))
        }
        return outcome
    }

    /** As a patch, but what is sent to a row that is not live is not kept: the record that is there stays open. */
    private fun patchResolving(mutationId: String, target: Ref, set: ChangeSet): Outcome {
        if (!set.changes.values.all { it.isCanonical }) return Outcome.Rejected(Reason.NOT_CANONICAL)
        val row = live(target) ?: return Outcome.Rejected(Reason.DELETED)
        return compareAndSet(mutationId, target, row, set)
    }

    /** Applied whether or not anything was left to delete: the row ends up gone. */
    private fun delete(ref: Ref): Outcome {
        when (ref.entity) {
            Entity.ITEM -> live(ref)?.let { rows.write(ref, JsonObject(it + (DELETED_AT to JsonPrimitive(instantText(now))))) }
            Entity.RELATION -> if (rows.tables.row(ref) != null) rows.bury(ref)
            Entity.TAG -> if (rows.tables.row(ref) != null) {
                for (relation in relationsAt(rows, setOf(ref.toString()))) rows.bury(relation)
                rows.bury(ref)
            }
            else -> return Outcome.Rejected(Reason.UNSUPPORTED_ENTITY)
        }
        return Outcome.Applied()
    }

    private fun restore(ref: Ref): Outcome {
        if (ref.entity != Entity.ITEM) return Outcome.Rejected(Reason.UNSUPPORTED_ENTITY)
        val item = rows.get(ref) ?: return Outcome.Rejected(Reason.DELETED)
        if (DELETED_AT in item) rows.write(ref, JsonObject(item - DELETED_AT))
        return Outcome.Applied()
    }

    private companion object {
        const val BLOB = "blob:"
        const val SCHEMA_VERSION = 1
        const val DELETED_AT = "deleted_at"

        /** How far past the owner's clock a recall may be dated: a device's clock is trusted this much. */
        val RECALL_CLOCK_LEAD: Duration = Duration.ofHours(24)

        val PATCHABLE = setOf(Entity.ITEM, Entity.ATTACHMENT, Entity.TAG, Entity.CAPTURE)

        val DATE_KEYS = setOf("all_day", "starts_at", "due_at", "ends_at")
    }
}

internal const val EVIDENCE_PURGED_AT = "evidence_purged_at"

private fun valueOf(row: JsonObject, key: String): JsonElement? =
    if (key.startsWith(FIELDS_PREFIX)) (row.getValue("fields") as JsonObject)[key.removePrefix(FIELDS_PREFIX)] else row[key]

private fun withValue(row: JsonObject, key: String, value: JsonElement?): JsonObject {
    if (key.startsWith(FIELDS_PREFIX)) {
        return JsonObject(row + ("fields" to withValue(row.getValue("fields") as JsonObject, key.removePrefix(FIELDS_PREFIX), value)))
    }
    return JsonObject(if (value == null) row - key else row + (key to value))
}

/** The Relations with an end among [ends], each `<entity>:<id>` or `blob:<sha256>`, by id. */
internal fun relationsAt(rows: Rows, ends: Set<String>): List<Ref> =
    ends.flatMap { rows.holding(Entity.RELATION, it) }
        .filter { (_, relation) -> relation["from"].textOrNull() in ends || relation["to"].textOrNull() in ends }
        .map { it.first }.distinct().let(::byId)

internal fun byId(refs: Collection<Ref>): List<Ref> = refs.sortedWith(compareBy(BY_CODE_POINT) { it.id })
