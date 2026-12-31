package campuslife.android.data

import campuslife.wire.ArtifactType
import campuslife.wire.Delete
import campuslife.wire.EntityName
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.LectureSessionFields
import campuslife.wire.MutableEntity
import campuslife.wire.NoteCards
import campuslife.wire.currentArtifact
import campuslife.wire.withExactNumbers
import campuslife.wire.wireJson
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The seam that makes cards of the questions of a lecture's note (#236). Which question has its card is [NoteCards]' to
 * say, of the Items shown: nothing is kept that says a card was made.
 */
class CardMaker(private val owner: OwnerDevice, private val items: UserData) {
    private val db = owner.db

    /** The note [id] of the session [session], of [blocks]. */
    class Note(val id: String, val session: String, private val blocks: List<JsonObject>) {
        /** The blocks that make a card, by id, each with the first block that asks the same question. */
        private val firstOf: Map<String, String> = buildMap {
            for (block in blocks) {
                val at = idOf(block) ?: continue
                if (at in this) continue
                val card = NoteCards.dataOf(block, id, courseId = null)?.let(::rowOf) ?: continue
                for (same in NoteCards.madeOf(blocks, id, listOf(card))) putIfAbsent(same, at)
            }
        }

        val questions: Set<String> get() = firstOf.keys

        /** One block of each question that is none of [made], in the note's order. */
        internal fun left(made: Set<String>): List<String> =
            blocks.mapNotNull(::idOf).distinct().filter { firstOf[it] == it && it !in made }

        internal fun madeOf(cards: List<JsonObject>): Set<String> = NoteCards.madeOf(blocks, id, cards)

        internal fun dataOf(block: String, course: String?): ItemData? =
            blocks.firstOrNull { idOf(it) == block }?.let { NoteCards.dataOf(it, id, course) }

        private fun idOf(block: JsonObject): String? = (block["id"] as? JsonPrimitive)?.content
    }

    /** The cards of a note: whether each block that makes one has its card, by the block's id, and how many are [left] to make. */
    data class Cards(val of: Map<String, Boolean>, val left: Int)

    /** A card made here, as it was then: what tells whether it was changed since. */
    class Made internal constructor(internal val id: String, internal val row: JsonObject)

    /** The cards of [note], again each time the rows change. Computed on [Dispatchers.IO]. */
    fun observe(note: Note): Flow<Cards> = items.observeItems().map { cardsOf(note, it) }.conflate().distinctUntilChanged().flowOn(Dispatchers.IO)

    /**
     * Makes a card of the block [only], or with none of each question left, and returns the cards made. In one transaction with
     * finding that the question has none: two presses make one. Nothing is made of a session not shown, or of a note that is
     * not its current one.
     */
    fun make(note: Note, only: String? = null): List<Made> = owner.write {
        val session = sessionFor(note) ?: return@write emptyList()
        val course = (runCatching { session.typedFields() }.getOrNull() as? LectureSessionFields)?.courseId
        val has = note.madeOf(items.items().map { it.row })
        (if (only == null) note.left(has) else listOf(only).filter { it !in has }).mapNotNull { block ->
            val card = createItem(note.dataOf(block, course) ?: return@mapNotNull null)
            Made(card, checkNotNull(items.item(card)).row)
        }
    }

    /**
     * Puts the cards of [made] in the trash, but not one edited or recalled since: a delete names no value it was judged by.
     * Returns how many stay for that.
     */
    fun takeBack(made: List<Made>): Int = owner.write {
        made.count { card ->
            val shown = items.item(card.id) ?: return@count false
            if (shown.row.asWritten() != card.row.asWritten() || db.cache().holding(RECALL, card.id).isNotEmpty()) return@count true
            apply(Delete(UUID.randomUUID().toString(), MutableEntity.ITEM, card.id))
            false
        }
    }

    private fun cardsOf(note: Note, shown: List<UserData.ItemView>): Cards {
        val made = note.madeOf(shown.map { it.row })
        return Cards(note.questions.associateWith { it in made }, note.left(made).size)
    }

    /** The session of [note], when a card may be made of it now; within a write. */
    private fun sessionFor(note: Note): UserData.ItemView? {
        val ref = "$ITEM:${note.session}"
        val notes = db.cache().artifactsOf(ref, emptyList()).map { wireJson.parseToJsonElement(it.data).jsonObject }
        val current = currentArtifact(notes, ref, ArtifactType.LECTURE_NOTE.value)?.get("id") as? JsonPrimitive
        return if (current?.content == note.id) items.item(note.session)?.takeIf { it.kind == ItemKind.LECTURE_SESSION } else null
    }

    private companion object {
        val ITEM = EntityName.ITEM.value
        val RECALL = EntityName.RECALL.value

        /** What of an Item a user writes; the rest of its row is the owner's. */
        val WRITTEN = setOf("title", "body", "starts_at", "due_at", "ends_at", "all_day", "fields")

        fun JsonObject.asWritten(): Map<String, JsonElement> = filterKeys { it in WRITTEN }.mapValues { (_, value) -> value.withExactNumbers() }

        fun rowOf(card: ItemData): JsonObject = wireJson.encodeToJsonElement(ItemData.serializer(), card).jsonObject
    }
}
