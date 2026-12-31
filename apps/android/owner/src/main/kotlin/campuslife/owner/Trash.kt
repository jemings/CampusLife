package campuslife.owner

import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private val TRASH_AFTER = Duration.ofDays(30)
private const val DELETED_AT = "deleted_at"

/** Which Items may leave the trash for good: deleted before [cutoff], and not written since the rev [upTo]. */
internal class TrashEnd private constructor(private val cutoff: String, private val upTo: Long) {
    /** The Items to be looked at, the one deleted first before the others, and of two deleted at once the one of the lower id. */
    fun due(rows: Rows): List<Ref> = rows.holding(Entity.ITEM, DELETED_AT)
        .filter { (_, item) -> letsGo(item) }
        .sortedBy { (_, item) -> item.deletedAt }
        .map { it.first }

    private fun letsGo(item: JsonObject): Boolean =
        item.deletedAt.let { it != null && it < cutoff } && item.getValue("rev").jsonPrimitive.long <= upTo

    /**
     * Buries the Item with its ConflictRecords, its Relations and its recalls, in this order and each by id. False, and nothing
     * is written, when it may not go or has an open record: a conflict the user has not settled keeps its Item (D24 decision 2).
     */
    fun expire(rows: Rows, item: Ref): Boolean {
        if (rows.get(item)?.let(::letsGo) != true) return false
        val records = rows.holding(Entity.CONFLICT_RECORD, "$item").filter { (_, record) -> targetOf(record) == item }
        if (records.any { (_, record) -> "set" in record }) return false
        val recalls = rows.holding(Entity.RECALL, item.id).filter { (_, recall) -> recall["item_id"].textOrNull() == item.id }
        for (ref in records.map { it.first } + relationsAt(rows, setOf("$item")) + recalls.map { it.first } + item) rows.bury(ref)
        return true
    }

    private val JsonObject.deletedAt: String? get() = get(DELETED_AT).textOrNull()

    companion object {
        /** Whatever is in the trash. */
        val NOW = TrashEnd("9999-12-31T23:59:59.999Z", Long.MAX_VALUE)

        /** What was deleted more than [TRASH_AFTER] before [now]. */
        fun after30Days(now: Instant, upTo: Long) = TrashEnd(instantText(now - TRASH_AFTER), upTo)
    }
}
