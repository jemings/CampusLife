package campuslife.android.data

import campuslife.wire.EntityName
import campuslife.wire.ItemKind
import campuslife.wire.wireJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.Instant

/** The Items the user threw away, and their end. [wrote] runs after a write, once it is stored. */
class Trash(private val owner: OwnerDevice, private val wrote: () -> Unit = {}) {
    /**
     * An Item in the trash since [deletedAt]. One that [isHeld] has a conflict the user has not settled, and is not deleted for
     * good before (D24 decision 2).
     */
    data class Entry(val id: String, val kind: ItemKind, val title: String, val deletedAt: Instant, val isHeld: Boolean = false) {
        /** It is not deleted before then on its own; later it is, as time the phone is off is not counted ([OwnerDevice.look]). */
        val staysUntil: Instant get() = deletedAt + OwnerDevice.TRASH
    }

    /** What is in the trash, the last thrown away first. */
    fun observe(): Flow<List<Entry>> = owner.db.cache().observeTrash().map(::entriesOf)

    /** Deletes for good those of [ids] that are in the trash, all in one step; returns those that went. */
    fun deleteForGood(ids: Set<String>): Set<String> {
        val gone = owner.letGo(ids)
        if (gone.isNotEmpty()) afterCommit(wrote)
        return gone
    }

    private fun entriesOf(rows: List<CachedRow>): List<Entry> {
        val (items, records) = rows.partition { it.entity == EntityName.ITEM.value }
        val held = heldItems(records)
        return items.map(::json).mapNotNull { item ->
            val at = item.text("deleted_at") ?: return@mapNotNull null
            val id = item.text("id")!!
            Entry(id, ItemKind(item.text("kind")!!), item.text("title")!!, Instant.parse(at), isHeld = id in held)
        }.sortedByDescending { it.deletedAt }
    }

}

/** The ids of the Items a conflict the user has not settled keeps, by the conflict [records]. */
internal fun heldItems(records: List<CachedRow>): Set<String> =
    records.map(::json).filter { "set" in it }.mapNotNullTo(HashSet()) { it.text("entity_ref")?.takeIf { ref -> ref.startsWith("item:") }?.removePrefix("item:") }

private fun json(row: CachedRow): JsonObject = wireJson.parseToJsonElement(row.data).jsonObject

private fun JsonObject.text(member: String): String? = (get(member) as? JsonPrimitive)?.takeIf { it.isString }?.content
