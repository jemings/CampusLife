package campuslife.owner

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The rows within one transaction, as JSON. Every write of a row goes through here: it takes the next rev, and a row that goes
 * takes its content out of the Outbox with it (D50).
 */
internal class Rows(val tables: OwnerTables) {
    fun get(ref: Ref): JsonObject? = tables.row(ref)?.let(::rowJson)

    /** The rows of [entity] that hold [text] somewhere, by id; the caller reads whether where is what it means. */
    fun holding(entity: Entity, text: String): List<Pair<Ref, JsonObject>> =
        tables.rowsHolding(entity, text).map { it.ref to rowJson(it.data) }.sortedWith(compareBy(BY_CODE_POINT) { it.first.id })

    fun write(ref: Ref, data: JsonObject) {
        val rev = tables.nextRev()
        val row = if (ref.entity in CARRYING_REV) JsonObject(data + ("rev" to JsonPrimitive(rev))) else data
        tables.put(Row(ref, rev, canonical(row)))
    }

    /** [purgedAt] is null for what no purge took. */
    fun bury(ref: Ref, purgedAt: String? = null) {
        tables.bury(Tombstone(ref, tables.nextRev(), purgedAt))
        if (ref.entity !in WITHOUT_CONTENT) dropContentOf(ref)
    }

    /** Of the row that went, and of what the user kept or sent for it in a conflict. */
    private fun dropContentOf(ref: Ref) {
        val records = holding(Entity.CONFLICT_RECORD, ref.toString()).filter { (_, record) -> targetOf(record) == ref }.map { it.first }
        for (each in records + ref) {
            for (answered in tables.answeredHolding(each.id)) if (hasContentOfWhatIsGone(answered)) tables.remember(answered.withoutContent())
        }
    }

    fun remember(sent: SentMutation, result: JsonObject) {
        val (entity, id) = rowNamedBy(sent.json)
        val answered = AnsweredMutation(sent.id, sent.json["op"].textOrNull().orEmpty(), entity, id, sent.body, result.toString())
        tables.remember(if (hasContentOfWhatIsGone(answered)) answered.withoutContent() else answered)
    }

    private fun rowNamedBy(mutation: JsonObject): Pair<String, String> = when (mutation["op"].textOrNull()) {
        "capture.commit" -> Entity.CAPTURE.wire to (mutation["capture"] as? JsonObject)?.get("id").textOrNull().orEmpty()
        "conflict.resolve" -> Entity.CONFLICT_RECORD.wire to mutation["conflict_record_id"].textOrNull().orEmpty()
        else -> mutation["entity"].textOrNull().orEmpty() to mutation["id"].textOrNull().orEmpty()
    }

    /**
     * What always holds of the Outbox (D50, owner/owner.sql): no answered Mutation has content for an Item, a Capture or an
     * Attachment that is in tombstone, nor for a ConflictRecord that is not there, or whose row is not. A Mutation the
     * contract refused is read too, so nothing here takes a member for granted.
     */
    private fun hasContentOfWhatIsGone(answered: AnsweredMutation): Boolean {
        val mutation = rowJson(answered.body)
        if (CONTENT.none { it in mutation }) return false
        val capture = mutation["capture"] as? JsonObject
        val attachments = (capture?.get("attachments") as? JsonArray).orEmpty().map { (it as? JsonObject)?.get("id") }
        val written = (attachments + capture?.get("id") + mutation["id"]).mapNotNull { it.textOrNull() }
        if (written.any { id -> WITH_CONTENT.any { isGone(Ref(it, id)) } }) return true
        val record = Ref(Entity.CONFLICT_RECORD, mutation["conflict_record_id"].textOrNull() ?: return false)
        val kept = get(record) ?: return true
        return get(targetOf(kept)) == null
    }

    private fun isGone(ref: Ref): Boolean = tables.tombstone(ref) != null

    private fun AnsweredMutation.withoutContent(): AnsweredMutation = copy(body = canonical(JsonObject(rowJson(body) - CONTENT)))

    private companion object {
        val CARRYING_REV = setOf(Entity.ITEM, Entity.ANNOTATION_LAYER)

        /** The members of a Mutation that hold what the user wrote. */
        val CONTENT = setOf("data", "set", "capture")

        /** D50 names no content of these, and no conflict is kept for one, so the Outbox is not looked through. */
        val WITHOUT_CONTENT = setOf(Entity.RELATION, Entity.RECALL)

        val WITH_CONTENT = listOf(Entity.ITEM, Entity.CAPTURE, Entity.ATTACHMENT)
    }
}

/** The row a ConflictRecord's changes were sent to. */
internal fun targetOf(record: JsonObject): Ref = Ref.parse(record.getValue("entity_ref").text)!!
