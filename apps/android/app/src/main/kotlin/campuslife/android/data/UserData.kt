package campuslife.android.data

import campuslife.wire.CreateItem
import campuslife.wire.Delete
import campuslife.wire.ItemData
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.Restore
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import campuslife.wire.textColumns
import campuslife.wire.textHash
import campuslife.wire.withExactNumbers
import campuslife.wire.wireJson
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Queues the create of an Item from [data], its text NFC, and returns its id; holding the transaction. */
internal fun CampusLifeDatabase.queueCreate(data: ItemData): String {
    require(data.title.isNotEmpty()) { "an Item has a title" }
    val id = UUID.randomUUID().toString()
    val canonical = data.copy(
        title = nfc(data.title),
        body = data.body?.let { nfc(it) },
        fields = data.fields.canonical().jsonObject,
    )
    enqueue(CreateItem(UUID.randomUUID().toString(), id, canonical), TransferState.PENDING)
    return id
}

private fun JsonElement.canonical(): JsonElement = nfcStrings().withExactNumbers()

/** One row a patch or delete names. */
data class EntityRef(val entity: MutableEntity, val id: String)

/**
 * The write seam for user data (decision 5): ids, mutation_ids and every set entry's from are made in here.
 * What it shows is the Hub's last state with this device's unfinished Mutations laid over it. [wrote] runs after
 * each write that queued a Mutation, once it is queued.
 */
class UserData(private val db: CampusLifeDatabase, private val wrote: () -> Unit = {}) {
    /** An Item as shown; [pending] while a Mutation of it has not been answered. */
    data class ItemView(val id: String, val kind: ItemKind, val row: JsonObject, val pending: Boolean) {
        val title: String get() = row.getValue("title").jsonPrimitive.content

        fun typedFields(): ItemFields = ItemFields.read(kind, row["fields"]?.jsonObject ?: JsonObject(emptyMap()))
    }

    /** Creates an Item and returns its id. */
    fun create(data: ItemData): String {
        val id = db.inTransaction { db.queueCreate(data) }
        afterCommit(wrote)
        return id
    }

    /**
     * Creates the Items of [list] in one local transaction, all or none, and returns their ids in its order: a repeat's
     * Items are queued together and replanned once (#117 decision 7).
     */
    fun createAll(list: List<ItemData>): List<String> {
        require(list.isNotEmpty()) { "no Item to create" }
        val ids = db.inTransaction { list.map { db.queueCreate(it) } }
        afterCommit(wrote)
        return ids
    }

    /**
     * Sets each key (a column or fields.<key>) to its value; JsonNull removes it. A key in [seen] goes out with the
     * value the user saw there, JsonNull for absent, as its from (D18), so a value another device wrote since is a
     * conflict at the Hub; any other key goes out over what is shown now. A key already at its value is left out.
     */
    fun patch(ref: EntityRef, changes: Map<String, JsonElement>, seen: Map<String, JsonElement> = emptyMap()) {
        if (db.inTransaction { queuePatch(ref, changes, seen) }) afterCommit(wrote)
    }

    fun delete(ref: EntityRef) {
        db.inTransaction {
            requireShown(ref)
            db.enqueue(Delete(UUID.randomUUID().toString(), ref.entity, ref.id), TransferState.PENDING)
        }
        afterCommit(wrote)
    }

    /**
     * The id of an Item shown that is [same] as the one [data] describes, or of one created from [data] when none
     * is; two calls at once find one Item (D10's LectureSession find-or-create).
     */
    fun findOrCreate(data: ItemData, same: (ItemView) -> Boolean): String {
        var created = false
        val id = db.inTransaction {
            shownItems(db.outbox().itemLayers()).firstOrNull(same)?.id ?: db.queueCreate(data).also { created = true }
        }
        if (created) afterCommit(wrote)
        return id
    }

    /** What [observeItems] shows now. */
    fun items(): List<ItemView> = shownItems(db.outbox().itemLayers())

    /** Items as shown, soft-deleted ones left out. */
    fun observeItems(): Flow<List<ItemView>> = db.outbox().observeItemLayers().map(::shownItems)

    /** One Item: as [observeItems] shows it, and null when it is not here or, as [trashed] tells, is deleted. */
    data class Held(val item: ItemView?, val trashed: Boolean)

    /** The Item [id] alone, as it changes. */
    fun observeItem(id: String): Flow<Held> = db.outbox().observeItemLayersOf(id).map { heldOf(id, it) }

    /** What [observeItem] shows now. */
    fun item(id: String): ItemView? = heldOf(id, db.outbox().itemLayersOf(id)).item

    /**
     * The Items a conflict line shows on (#117 decisions 5, 6), each with the keys of [CONFLICT_KEYS] whose latest
     * answered Mutation from this device the Hub answered with that key not written, as long as the Outbox keeps the
     * answer (SENT_RETENTION_DAYS). A later answer for the same key, applied or refused, takes the key away; an answer
     * for another key of the Item leaves it.
     */
    fun observeConflicted(): Flow<Map<String, Set<String>>> = db.outbox().observeAnswersOf(MutableEntity.ITEM.wireName()).map(::lostKeys)

    /** Holding the transaction; false when every key was already at its value and nothing was queued. */
    private fun queuePatch(ref: EntityRef, changes: Map<String, JsonElement>, seen: Map<String, JsonElement>): Boolean {
        for (key in changes.keys) require(SET_KEY.matches(key) && key != FIELDS) { "$key is not a set key" }
        require(changes.keys.containsAll(seen.keys)) { "a seen value for a key not set" }
        val shown = requireShown(ref).row
        val hashed = textColumns[ref.entity].orEmpty()
        val set = changes
            .mapValues { (_, to) -> to.canonical() }
            .mapValues { (key, to) -> (seen[key]?.canonical() ?: valueAt(shown, key)) to to }
            .filter { (_, change) -> change.first != change.second }
            .mapValues { (key, change) ->
                val (from, to) = change
                val check = if (key in hashed) Seen.TextHash(textOf(from)?.let(::textHash)) else Seen.Value(from.withExactNumbers())
                SetEntry(check, to)
            }
        if (set.isEmpty()) return false
        db.enqueue(Patch(UUID.randomUUID().toString(), ref.entity, ref.id, set), TransferState.PENDING)
        return true
    }

    private fun shownItems(layers: List<ItemLayer>): List<ItemView> =
        layers.groupBy { it.id }.mapNotNull { (id, rows) -> heldOf(id, rows).item }

    /** The Item [id] of its cached row and the outbox rows over it, all in [rows]. */
    private fun heldOf(id: String, rows: List<ItemLayer>): Held {
        val base = rows.firstOrNull { it.state == null }?.json
        val shown = fold(base, rows.mapNotNull { row -> row.state?.let { Layer(row.json, it, row.result) } })
        val item = shown?.takeUnless { it.deleted }
            ?.let { ItemView(id, ItemKind(it.row.getValue("kind").jsonPrimitive.content), it.row, it.pending) }
        return Held(item, trashed = shown?.deleted == true)
    }

    /** One outbox row laid over the cache; [result] is the answer that ended its sending, if any. */
    private class Layer(val body: String, val state: String, val result: String?) {
        /** The keys of a partly applied patch the Hub kept its own value for: the cache shows those. */
        fun conflicted(): List<String> =
            result?.let { wireJson.decodeFromString(MutationResult.serializer(), it).decided().conflictedFields }.orEmpty()
    }

    private class Shown(val row: JsonObject, val deleted: Boolean, val pending: Boolean)

    /** Whether the row [ref] names is shown now, not deleted here or at the Hub; holding the transaction. */
    internal fun shows(ref: EntityRef): Boolean = shown(ref) != null

    private fun requireShown(ref: EntityRef): Shown = requireNotNull(shown(ref)) { "${ref.entity.wireName()} ${ref.id} is not shown" }

    private fun shown(ref: EntityRef): Shown? {
        val entity = ref.entity.wireName()
        val base = db.cache().get(entity, ref.id)?.data
        return fold(base, db.outbox().overlayOf(entity, ref.id).map { Layer(it.body, it.state, it.result) })?.takeUnless { it.deleted }
    }

    private fun fold(base: String?, layers: List<Layer>): Shown? {
        var row = base?.let { wireJson.parseToJsonElement(it).jsonObject }
        var deleted = row?.get(DELETED_AT).let { it != null && it != JsonNull }
        var pending = false
        for (layer in layers) {
            when (val mutation = wireJson.decodeFromString(MutationSerializer, layer.body)) {
                is CreateItem -> {
                    row = created(mutation)
                    deleted = false
                }
                is Patch -> row = row?.let { overlay(it, mutation.set - layer.conflicted().toSet()) }
                is Delete -> deleted = true
                is Restore -> deleted = false
                else -> Unit
            }
            if (layer.state in UNANSWERED) pending = true
        }
        return row?.let { Shown(it, deleted, pending) }
    }

    private fun created(create: CreateItem): JsonObject {
        val data = create.data.copy(fields = create.data.fields.withExactNumbers().jsonObject)
        return JsonObject(mapOf(ID to JsonPrimitive(create.id)) + wireJson.encodeToJsonElement(ItemData.serializer(), data).jsonObject)
    }

    private fun overlay(row: JsonObject, set: Map<String, SetEntry>): JsonObject =
        set.entries.fold(row.with(FIELDS, JsonObject((row[FIELDS] as? JsonObject).orEmpty() - "forked_from_block"))) { shown, (key, entry) ->
            val field = key.removePrefix(FIELDS_PREFIX)
            if (field == key) {
                shown.with(key, entry.to)
            } else {
                shown.with(FIELDS, (shown[FIELDS] as? JsonObject ?: JsonObject(emptyMap())).with(field, entry.to))
            }
        }

    private fun valueAt(row: JsonObject, key: String): JsonElement {
        val field = key.removePrefix(FIELDS_PREFIX)
        val value = if (field == key) row[key] else (row[FIELDS] as? JsonObject)?.get(field)
        return value ?: JsonNull
    }

    private fun textOf(value: JsonElement): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.with(key: String, value: JsonElement): JsonObject =
        JsonObject(if (value == JsonNull) this - key else this + (key to value))

    private companion object {
        const val ID = "id"
        const val FIELDS = "fields"
        const val FIELDS_PREFIX = "fields."
        const val DELETED_AT = "deleted_at"
        val SET_KEY = Regex("[a-z][a-z_]*|fields\\.[a-z][a-z_]*")
        val UNANSWERED = setOf(TransferState.HELD.column, TransferState.PENDING.column)
    }
}

/** The keys the "할 일" tab and its Item screen show and edit, which a conflict line speaks for (#117). */
internal val CONFLICT_KEYS: Set<String> = setOf("fields.progress", "fields.reminders", "due_at")

/** The per-key rule of the conflict line, over [answers] in their Outbox order: the latest answer for a key decides it. */
internal fun lostKeys(answers: List<EntityAnswer>): Map<String, Set<String>> {
    val lost = HashMap<String, MutableSet<String>>()
    for (answer in answers.sortedBy { it.seq }) {
        val patch = runCatching { wireJson.decodeFromString(MutationSerializer, answer.body) }.getOrNull() as? Patch ?: continue
        val result = answer.result?.let { runCatching { wireJson.decodeFromString(MutationResult.serializer(), it) }.getOrNull() }?.decided() ?: continue
        val keys = lost.getOrPut(answer.id) { HashSet() }
        for (key in patch.set.keys intersect CONFLICT_KEYS) {
            if (result.lost(key)) keys += key else keys -= key
        }
    }
    return lost.filterValues { it.isNotEmpty() }
}

/** The Hub kept another device's value of [key]: a conflict that names it, or that wrote only other keys. */
private fun MutationResult.lost(key: String): Boolean =
    result == MutationOutcome.CONFLICT && (conflictedFields?.contains(key) ?: (appliedFields?.contains(key) != true))
