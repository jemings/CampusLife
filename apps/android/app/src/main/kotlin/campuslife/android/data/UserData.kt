package campuslife.android.data

import campuslife.android.cards.StudyCourse
import campuslife.wire.CreateItem
import campuslife.wire.CreateRelation
import campuslife.wire.Delete
import campuslife.wire.ItemData
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.Seen
import campuslife.wire.Restore
import campuslife.wire.SetEntry
import campuslife.wire.withExactNumbers
import campuslife.wire.wireJson
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Creates an Item from [data], its text NFC, and returns its id, which is [id] when its maker gave it one before. */
internal fun OwnerDevice.Writing.createItem(data: ItemData, id: String = UUID.randomUUID().toString()): String {
    require(data.title.isNotEmpty()) { "an Item has a title" }
    val canonical = data.copy(
        title = nfc(data.title),
        body = data.body?.let { nfc(it) },
        fields = data.fields.canonical().jsonObject,
    )
    apply(CreateItem(UUID.randomUUID().toString(), id, canonical))
    return id
}

internal fun JsonElement.canonical(): JsonElement = nfcStrings().withExactNumbers()

/** The owner does not have the row an edit names: it is gone for good. */
internal class NotHeld(message: String) : IllegalArgumentException(message)

/** One row a patch or delete names. */
data class EntityRef(val entity: MutableEntity, val id: String)

/**
 * The write seam for user data (decision 5): ids, mutation_ids and every set entry's from are made in here. [wrote] runs
 * after each write, once it is stored.
 */
class UserData(private val owner: OwnerDevice, private val wrote: () -> Unit = {}) {
    private val db = owner.db

    /**
     * What this phone had written of an Item as it was read: the [newest] Mutation it kept of it, null for none. It is an id
     * and no place in the Outbox, as the Mutation may be forgotten since.
     */
    data class Mark(val newest: String? = null)

    /** The values a screen drew at the keys an edit reads or sets, JsonNull for absent, and the [mark] of what it drew them from. */
    data class Drawn(val values: Map<String, JsonElement>, val mark: Mark = Mark())

    /** The Mutation [mutationId], which set what an edit chose. */
    data class Wrote internal constructor(val mutationId: String)

    /** An Item as shown. */
    data class ItemView(
        val id: String,
        val kind: ItemKind,
        val row: JsonObject,
        val mark: Mark = Mark(),
    ) {
        val title: String get() = row.getValue("title").jsonPrimitive.content

        fun typedFields(): ItemFields = ItemFields.read(kind, row["fields"]?.jsonObject ?: JsonObject(emptyMap()))
    }

    /** Creates an Item and returns its id. */
    fun create(data: ItemData): String {
        val id = owner.write { createItem(data) }
        afterCommit(wrote)
        return id
    }

    /**
     * Creates the Items of [list] in one transaction, all or none, and returns their ids in its order: a repeat's Items are
     * created together and replanned once (#117 decision 7).
     */
    fun createAll(list: List<ItemData>, about: String? = null): List<String> {
        require(list.isNotEmpty()) { "no Item to create" }
        val ids = owner.write {
            val to = about?.let { EntityRef(MutableEntity.ITEM, it) }?.takeIf(::shows)?.let { "item:${it.id}" }
            list.map { data ->
                createItem(data).also { id ->
                    val tie = RelationData("item:$id", RelationType.ABOUT, to ?: return@also)
                    apply(CreateRelation(UUID.randomUUID().toString(), "${tie.from}|${tie.type.value}|${tie.to}", tie))
                }
            }
        }
        afterCommit(wrote)
        return ids
    }

    /**
     * An edit made on a screen that drew [drawn]: sets each key [changes] gives (a column or fields.<key>), one of [drawn]'s,
     * to its value; JsonNull removes it. What it goes over is worked out here, as it is stored ([OwnWrites]): this phone's own
     * writes since the drawing are followed, and another device's value is not, so the owner answers that with a conflict (D18).
     * [changes] is given the values the edit goes over, and gives null for no edit. A value that is there already is not
     * written; but one that another device's value took the place of since, or that comes after a write another device's value
     * won over, goes over what the screen drew, though it is the same, for the owner to keep it in a conflict. Returns the
     * Mutation that sets what was chosen, this one or an earlier one of this phone; null when no write of its own does.
     */
    fun patch(ref: EntityRef, drawn: Drawn, changes: (Map<String, JsonElement>) -> Map<String, JsonElement>?): Wrote? {
        var written: String? = null
        val made = owner.write {
            val shown = requireShown(ref)
            val own = ownWrites(ref)
            val over = drawn.values.mapValues { (key, value) ->
                requireKey(key)
                own.over(key, OwnWrites.seenOf(ref.entity, key, value), drawn.mark)
            }
            val wanted = changes(over.mapValues { (key, from) -> (from.value as? Seen.Value)?.from ?: drawn.values.getValue(key) })
            val set = LinkedHashMap<String, SetEntry>()
            var there: String? = null
            for ((key, value) in wanted.orEmpty()) {
                val to = OwnWrites.seenOf(ref.entity, key, value)
                val from = requireNotNull(over[key]) { "$key was not drawn" }
                val before = OwnWrites.seenOf(ref.entity, key, drawn.values.getValue(key))
                // The value drawn is a choice only once this phone wrote since.
                val isChoice = before != to || from.by != null
                val gone = isChoice && OwnWrites.seenOf(ref.entity, key, valueAt(shown, key)) != to
                when {
                    from.value != to -> set[key] = SetEntry(from.value, value.canonical())
                    from.passed || gone -> set[key] = SetEntry(before, value.canonical())
                    else -> there = from.by
                }
            }
            written = applyPatch(ref, set)
            (written ?: there)?.let(::Wrote)
        }
        if (written != null) afterCommit(wrote)
        return made
    }

    /** What the row [ref] has at [keys] now, for an edit to go over; null when it is not here, or in the trash unless [orTrashed]. */
    fun drawn(ref: EntityRef, keys: Set<String>, orTrashed: Boolean = false): Drawn? {
        // Before the row: a write between the two is this phone's own, which the edit follows.
        val newest = db.outbox().keptOf(ref.entity.wireName(), ref.id).lastOrNull()?.mutationId
        val row = rowOf(ref)?.takeIf { orTrashed || !isDeleted(it) } ?: return null
        return Drawn(keys.associateWith { valueAt(row, it) }, Mark(newest))
    }

    /** Puts back at [key] what the write [made] of the row went over. A write that met a conflict has nothing to take back. */
    fun takeBack(ref: EntityRef, made: Wrote, key: String) {
        val written = owner.write {
            requireShown(ref)
            val (from, to) = ownWrites(ref).back(made.mutationId, key) ?: return@write null
            if (from == to) null else applyPatch(ref, mapOf(key to SetEntry(from, (to as Seen.Value).from)))
        }
        if (written != null) afterCommit(wrote)
    }

    /** Whether what [made] set at [key] of the row stands: not when another value was kept there. */
    fun observeStands(ref: EntityRef, made: Wrote, key: String): Flow<Boolean> = db.outbox().observeMutation(made.mutationId).map { row ->
        row == null || runCatching { OwnWrites(ref.entity, listOf(row)).stands(row.mutationId, key) }.getOrDefault(false)
    }

    fun delete(ref: EntityRef) {
        owner.write {
            requireShown(ref)
            apply(Delete(UUID.randomUUID().toString(), ref.entity, ref.id))
        }
        afterCommit(wrote)
    }

    /** Takes the row out of the trash, back to where it was. */
    fun restore(ref: EntityRef) {
        owner.write {
            val row = rowOf(ref) ?: throw NotHeld("${ref.entity.wireName()} ${ref.id} is not on this phone")
            require(isDeleted(row)) { "${ref.entity.wireName()} ${ref.id} is not in the trash" }
            apply(Restore(UUID.randomUUID().toString(), ref.entity, ref.id))
        }
        afterCommit(wrote)
    }

    /**
     * The id of an Item shown that is [same] as the one [data] describes, or of one created from [data] when none
     * is; two calls at once find one Item (D10's LectureSession find-or-create).
     */
    fun findOrCreate(data: ItemData, same: (ItemView) -> Boolean): String {
        var created = false
        val id = owner.write { items().firstOrNull(same)?.id ?: createItem(data).also { created = true } }
        if (created) afterCommit(wrote)
        return id
    }

    /** What [observeItems] shows now. */
    fun items(): List<ItemView> = db.cache().items().mapNotNull { heldOf(it).item }

    /** Items as shown, soft-deleted ones left out. */
    fun observeItems(): Flow<List<ItemView>> = db.cache().observeItems().map { rows -> rows.mapNotNull { heldOf(it).item } }

    /** The courses shown, by title, as what has a course chooses it. */
    fun observeCourses(): Flow<List<StudyCourse>> = observeItems().map { items ->
        items.filter { it.kind == ItemKind.COURSE }.map { StudyCourse(it.id, it.title) }.sortedWith(compareBy({ it.title }, { it.id }))
    }.distinctUntilChanged()

    /** One Item: as [observeItems] shows it, and null when it is not here or, as [trashed] tells, is deleted. */
    data class Held(val item: ItemView?, val trashed: Boolean)

    /** The Item [id] alone, as it changes. */
    fun observeItem(id: String): Flow<Held> = db.cache().observeItem(id).map(::heldOf)

    /** What [observeItem] shows now. */
    fun item(id: String): ItemView? = heldOf(db.cache().item(id)).item

    /** The Item [id], in the trash or not; null for one that is gone for good. */
    fun itemOrTrashed(id: String): ItemView? = db.cache().item(id)?.let { viewOf(it, wireJson.parseToJsonElement(it.json).jsonObject) }

    /**
     * The Items a conflict line shows on (#117 decisions 5, 6), each with the keys of [CONFLICT_KEYS] whose latest
     * answered Mutation from this phone did not write that key, as long as the Outbox keeps the answer ([OwnerDevice.look]). A
     * later answer for the same key, applied or refused, takes the key away; an answer
     * for another key of the Item leaves it.
     */
    fun observeConflicted(): Flow<Map<String, Set<String>>> = db.outbox().observeAnswersOf(MutableEntity.ITEM.wireName()).map(::lostKeys)

    private fun requireKey(key: String) = require(SET_KEY.matches(key) && key != FIELDS) { "$key is not a set key" }

    /** Applies a patch of [set] and returns its id, null for none. */
    private fun OwnerDevice.Writing.applyPatch(ref: EntityRef, set: Map<String, SetEntry>): String? {
        if (set.isEmpty()) return null
        val id = UUID.randomUUID().toString()
        apply(Patch(id, ref.entity, ref.id, set))
        return id
    }

    private fun ownWrites(ref: EntityRef) = OwnWrites(ref.entity, db.outbox().keptOf(ref.entity.wireName(), ref.id))

    private fun heldOf(held: ItemRow?): Held {
        val row = held?.let { wireJson.parseToJsonElement(it.json).jsonObject } ?: return Held(null, trashed = false)
        return if (isDeleted(row)) Held(null, trashed = true) else Held(viewOf(held, row), trashed = false)
    }

    private fun viewOf(held: ItemRow, row: JsonObject) = ItemView(held.id, ItemKind(row.getValue("kind").jsonPrimitive.content), row, Mark(held.newest))

    /** Whether the row [ref] names is here, in the trash or not. */
    fun holds(ref: EntityRef): Boolean = rowOf(ref) != null

    /** Whether the row [ref] names is there and not in the trash; within a write. */
    internal fun shows(ref: EntityRef): Boolean = rowOf(ref)?.let { !isDeleted(it) } == true

    private fun requireShown(ref: EntityRef): JsonObject {
        val row = rowOf(ref) ?: throw NotHeld("${ref.entity.wireName()} ${ref.id} is not on this phone")
        require(!isDeleted(row)) { "${ref.entity.wireName()} ${ref.id} is deleted" }
        return row
    }

    private fun rowOf(ref: EntityRef): JsonObject? =
        db.cache().get(ref.entity.wireName(), ref.id)?.let { wireJson.parseToJsonElement(it.data).jsonObject }

    private fun isDeleted(row: JsonObject): Boolean = row[DELETED_AT].let { it != null && it != JsonNull }

    private fun valueAt(row: JsonObject, key: String): JsonElement {
        val field = key.removePrefix(FIELDS_PREFIX)
        val value = if (field == key) row[key] else (row[FIELDS] as? JsonObject)?.get(field)
        return value ?: JsonNull
    }

    private companion object {
        const val FIELDS = "fields"
        const val FIELDS_PREFIX = "fields."
        const val DELETED_AT = "deleted_at"
        val SET_KEY = Regex("[a-z][a-z_]*|fields\\.[a-z][a-z_]*")
    }
}

/** The keys the "할 일" tab and its Item screen show and edit, which a conflict line speaks for (#117). */
internal val CONFLICT_KEYS: Set<String> = setOf(
    "title", "body", "starts_at", "due_at", "ends_at", "all_day", "fields.course_id", "fields.progress", "fields.reminders",
)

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
