package campuslife.android.data

import campuslife.wire.ArtifactType
import campuslife.wire.CreateItem
import campuslife.wire.Delete
import campuslife.wire.EntityName
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.LectureSessionFields
import campuslife.wire.MutableEntity
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.NoteCards
import campuslife.wire.RejectReason
import campuslife.wire.currentArtifact
import campuslife.wire.withExactNumbers
import campuslife.wire.wireJson
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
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
 * say, of the Items shown, the Hub's and those the Outbox still has: nothing is kept that says a card was made. [feed] is
 * how much of the feed the cache holds; [wrote] runs after a Mutation is queued.
 */
class CardMaker(
    private val db: CampusLifeDatabase,
    private val items: UserData,
    private val feed: StateFlow<FeedRead>,
    private val wrote: () -> Unit = {},
) {
    /** The note [id] of the session [session], of [blocks] as the Hub sent them. */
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

    /** The cards of a note: how each block that makes one stands, by its id, and how many cards are [left] to make. */
    data class Cards(val of: Map<String, Card>, val left: Int)

    sealed interface Card {
        /** Its question has a card; [unsent] while the Hub answered none. */
        data class Made(val unsent: Boolean) : Card

        /** It has none; [refused] when the Hub refused the one this phone made. */
        data class Unmade(val refused: Refusal? = null) : Card
    }

    /** That the Hub refused a card, for [reason] when it gave one this build knows. */
    data class Refusal(val reason: RejectReason?)

    /** A card made here, as it was then: what tells whether it was changed since. */
    class Made internal constructor(internal val id: String, internal val row: JsonObject)

    private class Refused(val seq: Long, val card: JsonObject, val why: Refusal)

    /** The cards of [note], again each time the cache or the Outbox changes. Computed on [Dispatchers.IO]. */
    fun observe(note: Note): Flow<Cards> = items.observeItems().map { cardsOf(note, it) }.conflate().distinctUntilChanged().flowOn(Dispatchers.IO)

    /**
     * Queues the create of a card of the block [only], or with none of each question left, and returns the cards made. In
     * one transaction with finding that the question has none: two presses make one. A card of the same question the Hub
     * refused leaves the Outbox, so that no move to another Hub sends both. Nothing is made while the feed is not here to
     * its end, of a session not shown, or of a note that is not its current one.
     */
    fun make(note: Note, only: String? = null): List<Made> {
        val made: List<Made> = db.inTransaction {
            val session = sessionFor(note) ?: return@inTransaction emptyList()
            val course = (runCatching { session.typedFields() }.getOrNull() as? LectureSessionFields)?.courseId
            val has = note.madeOf(items.items().map { it.row })
            val refused = refusals()
            (if (only == null) note.left(has) else listOf(only).filter { it !in has }).mapNotNull { block ->
                val data = note.dataOf(block, course) ?: return@mapNotNull null
                for (row in refused) if (block in note.madeOf(listOf(row.card))) db.outbox().remove(row.seq)
                val card = db.queueCreate(data)
                Made(card, checkNotNull(items.item(card)).row)
            }
        }
        if (made.isNotEmpty()) afterCommit(wrote)
        return made
    }

    /**
     * Puts the cards of [made] in the trash, but not one edited or recalled since, as on another device: a delete names no
     * value it was judged by, and the Hub would apply it over either. Returns how many stay for that. One the Hub refused
     * is not there to delete, and leaves the Outbox.
     */
    fun takeBack(made: List<Made>): Int {
        var queued = false
        val kept = db.inTransaction {
            made.count { card ->
                val last = db.outbox().lastOf(ITEM, card.id)
                val shown = items.item(card.id)
                when {
                    last?.state == TransferState.REJECTED.column -> db.outbox().remove(last.seq)
                    shown == null -> Unit
                    shown.row.asWritten() != card.row.asWritten() || db.cache().holding(RECALL, card.id).isNotEmpty() -> return@count true
                    else -> {
                        db.enqueue(Delete(UUID.randomUUID().toString(), MutableEntity.ITEM, card.id), TransferState.PENDING)
                        queued = true
                    }
                }
                false
            }
        }
        if (queued) afterCommit(wrote)
        return kept
    }

    private fun cardsOf(note: Note, shown: List<UserData.ItemView>): Cards {
        val waiting = creates(TransferState.PENDING).mapTo(HashSet()) { it.entityId }
        val made = note.madeOf(shown.map { it.row })
        val sent = note.madeOf(shown.filter { it.id !in waiting }.map { it.row })
        val refused = HashMap<String, Refusal>()
        for (row in refusals()) for (block in note.madeOf(listOf(row.card))) refused[block] = row.why
        return Cards(
            note.questions.associateWith { if (it in made) Card.Made(unsent = it !in sent) else Card.Unmade(refused[it]) },
            note.left(made).size,
        )
    }

    /** The session of [note], when a card may be made of it now; holding the transaction. */
    private fun sessionFor(note: Note): UserData.ItemView? {
        if (feed.value != FeedRead.WHOLE) return null
        val ref = "$ITEM:${note.session}"
        val notes = db.cache().artifactsOf(ref, emptyList()).map { wireJson.parseToJsonElement(it.data).jsonObject }
        val current = currentArtifact(notes, ref, ArtifactType.LECTURE_NOTE.value)?.get("id") as? JsonPrimitive
        return if (current?.content == note.id) items.item(note.session)?.takeIf { it.kind == ItemKind.LECTURE_SESSION } else null
    }

    /** The Items this phone made that the Hub refused, but those taken back before it answered. */
    private fun refusals(): List<Refused> = creates(TransferState.REJECTED).mapNotNull { row ->
        if (db.outbox().lastOf(ITEM, row.entityId)?.op == DELETE) return@mapNotNull null
        val create = wireJson.decodeFromString(MutationSerializer, row.body) as? CreateItem ?: return@mapNotNull null
        val reason = row.result?.let { wireJson.decodeFromString(MutationResult.serializer(), it).decided().reason }
        Refused(row.seq, rowOf(create.data), Refusal(reason))
    }

    private fun creates(state: TransferState): List<OutboxRow> =
        db.outbox().inState(state.column).filter { it.entity == ITEM && it.op == CREATE }

    private companion object {
        val ITEM = EntityName.ITEM.value
        val RECALL = EntityName.RECALL.value
        const val CREATE = "create"
        const val DELETE = "delete"

        /** What of an Item a user writes; the rest of its row is the Hub's. */
        val WRITTEN = setOf("title", "body", "starts_at", "due_at", "ends_at", "all_day", "fields")

        fun JsonObject.asWritten(): Map<String, JsonElement> = filterKeys { it in WRITTEN }.mapValues { (_, value) -> value.withExactNumbers() }

        fun rowOf(card: ItemData): JsonObject = wireJson.encodeToJsonElement(ItemData.serializer(), card).jsonObject
    }
}
