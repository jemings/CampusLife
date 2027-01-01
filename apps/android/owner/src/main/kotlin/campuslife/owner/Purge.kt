package campuslife.owner

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What an Item's fields say its text was written from. */
internal class Sources private constructor(val artifacts: List<Ref>, private val cited: List<String>) {
    /** Whether any of these, each `blob:<sha256>` or `capture:<id>`, is among what the Item cites. */
    fun cites(gone: Set<String>): Boolean = cited.any { it in gone }

    companion object {
        /** The members of a Locator that name a file or a recording. Handwriting is cited by its PDF and its strokes. */
        private val ANCHORS = listOf("blob" to "blob", "strokes" to "blob", "capture" to "capture")

        fun of(item: JsonObject): Sources {
            val fields = item.getValue("fields") as JsonObject
            val inputs = listOfNotNull(fields["forked_from_artifact"]) + (fields["input_artifacts"] as? JsonArray).orEmpty()
            val locators = (fields["refs"] as? JsonArray).orEmpty().flatMap { (it as JsonObject).getValue("locators") as JsonArray }
            return Sources(
                artifacts = inputs.mapNotNull { it.textOrNull() }.map { Ref(Entity.ARTIFACT, it) },
                cited = locators.flatMap { locator -> ANCHORS.mapNotNull { (member, kind) -> (locator as JsonObject)[member].textOrNull()?.let { "$kind:$it" } } },
            )
        }
    }
}

private const val AUDIO_SEGMENT = "audio_segment"

/**
 * Removes the Blob [sha256] and the Items [chosen] of those written from it (U2). Everything is judged before the first
 * write. The writes have an order, which rev shows: Relations, Attachments, recalls, Items, ConflictRecords, then the Items
 * that stay and are marked, each by id.
 *
 * A Blob goes only when no row names it: its Attachments go here, and any other row that could name it refuses the purge.
 */
internal fun purge(rows: Rows, sha256: String, chosen: Set<String>, now: String, hasFile: Boolean): Purge {
    val attachments = rows.holding(Entity.ATTACHMENT, sha256).filter { (_, attachment) -> attachment["blob_sha256"].textOrNull() == sha256 }
    if (attachments.isEmpty() && !hasFile) return Purge.Refused(Purge.Why.NOTHING_HELD)
    if (NOT_TAKEN.any { entity -> rows.tables.rowsHolding(entity, sha256).any { sha256 in it.data } }) return Purge.Refused(Purge.Why.STILL_NAMED)

    val recordings = attachments.filter { (_, attachment) -> attachment["role"].textOrNull() == AUDIO_SEGMENT }
        .map { (_, attachment) -> "${Entity.CAPTURE.wire}:${attachment.getValue("capture_id").text}" }
    val blob = "blob:$sha256"
    val gone = recordings.toSet() + blob
    val written = gone.flatMap { rows.holding(Entity.ITEM, it.substringAfter(':')) }.toMap().filterValues { Sources.of(it).cites(gone) }
    val items = chosen.map { Ref(Entity.ITEM, it) }.let(::byId)
    if (!written.keys.containsAll(items)) return Purge.Refused(Purge.Why.ITEM_NOT_REACHED)

    val files = attachments.map { it.first }
    val relations = relationsAt(rows, (files + items).map(Ref::toString).toSet() + blob)
    val recalls = items.flatMap { item -> rows.holding(Entity.RECALL, item.id).filter { (_, recall) -> recall["item_id"].textOrNull() == item.id } }.map { it.first }
    val records = (files + items).flatMap { ref -> rows.holding(Entity.CONFLICT_RECORD, "$ref").filter { (_, record) -> targetOf(record) == ref } }.map { it.first }

    for (ref in relations + files + byId(recalls) + items + byId(records)) rows.bury(ref, purgedAt = now)
    for (ref in byId(written.keys - items.toSet())) {
        rows.write(ref, JsonObject(written.getValue(ref) + (EVIDENCE_PURGED_AT to JsonPrimitive(now))))
    }
    rows.tables.forgetBlob(sha256)
    return Purge.Purged(listOf(sha256))
}

/**
 * Removes the Capture [id]: each Blob that is a file of it alone, by sha256, as [purge] does, and then what is left of it. The
 * writes of that have the order of a purge: Relations, Attachments whose Blobs another Capture holds too, the Capture,
 * ConflictRecords, then the Items marked that are not yet: one that lost the sound before keeps the time of that. Everything is
 * judged before the first write.
 */
internal fun purgeCapture(rows: Rows, id: String, now: String): Purge {
    val capture = Ref(Entity.CAPTURE, id)
    if (rows.get(capture) == null) return Purge.Refused(Purge.Why.NOTHING_HELD)

    fun files() = rows.holding(Entity.ATTACHMENT, id).filter { (_, attachment) -> attachment["capture_id"].textOrNull() == id }
    val alone = files().map { (_, attachment) -> attachment.getValue("blob_sha256").text }.distinct().sorted().filter { sha256 ->
        rows.holding(Entity.ATTACHMENT, sha256).none { (_, other) -> other["blob_sha256"].textOrNull() == sha256 && other["capture_id"].textOrNull() != id }
    }
    val isNamed = alone.any { sha256 -> NOT_TAKEN.any { entity -> rows.tables.rowsHolding(entity, sha256).any { sha256 in it.data } } } ||
        rows.holding(Entity.ARTIFACT, id).any { (_, artifact) -> artifact["subject_ref"].textOrNull() == "$capture" }
    if (isNamed) return Purge.Refused(Purge.Why.STILL_NAMED)
    for (sha256 in alone) purge(rows, sha256, chosen = emptySet(), now, hasFile = true)

    val gone = byId(files().map { it.first }) + capture
    val records = gone.flatMap { ref -> rows.holding(Entity.CONFLICT_RECORD, "$ref").filter { (_, record) -> targetOf(record) == ref } }.map { it.first }
    for (ref in relationsAt(rows, gone.map(Ref::toString).toSet()) + gone + byId(records)) rows.bury(ref, purgedAt = now)
    val citing = rows.holding(Entity.ITEM, id).toMap()
        .filterValues { Sources.of(it).cites(setOf("$capture")) && EVIDENCE_PURGED_AT !in it }
    for (ref in byId(citing.keys)) rows.write(ref, JsonObject(citing.getValue(ref) + (EVIDENCE_PURGED_AT to JsonPrimitive(now))))
    return Purge.Purged(alone)
}

/** What can name a Blob and is not taken here: an Artifact by its content or its inputs, a layer by its PDF, strokes or drawing. */
private val NOT_TAKEN = listOf(Entity.ARTIFACT, Entity.ANNOTATION_LAYER)
