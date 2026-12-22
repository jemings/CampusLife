package campuslife.android.data

import campuslife.android.agenda.AgendaList
import campuslife.android.cards.Cards
import campuslife.android.cards.Exam
import campuslife.android.cards.RefusedRecall
import campuslife.android.cards.RefusedRecalls
import campuslife.android.cards.StudyCard
import campuslife.android.cards.StudyCourse
import campuslife.wire.Agenda
import campuslife.wire.CreateRecall
import campuslife.wire.DateRange
import campuslife.wire.EntityName
import campuslife.wire.ExamFields
import campuslife.wire.FlashcardFields
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.MutableEntity
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Rating
import campuslife.wire.Recall
import campuslife.wire.RecallData
import campuslife.wire.RejectReason
import campuslife.wire.Snapshot
import campuslife.wire.snapshotsOf
import campuslife.wire.wireJson
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The seam of card reviews (#66): the cards with every recall that counts, and [record], which queues one more. A recall
 * is only ever created (decision 2), and no schedule is stored: it is computed from the cached recalls and those the
 * Outbox keeps, one of an id. [feed] is how much of the feed the cache holds; [wrote] runs after a recall is queued.
 */
class Recalls(
    private val db: CampusLifeDatabase,
    private val items: UserData,
    private val feed: StateFlow<FeedRead> = MutableStateFlow(FeedRead.WHOLE),
    private val wrote: () -> Unit = {},
) {
    /** What became of a rating. */
    enum class Recorded {
        STORED,

        /** The card was rated in that review before: one press counts, and this one queued nothing. */
        ALREADY,

        /** The card is not here any more, and nothing was stored. */
        GONE,
    }

    /** What the snapshots a card's evidence cites were fetched as, and their extractions, by sha256. */
    data class Cited(val snapshots: Map<String, Snapshot> = emptyMap(), val extractions: Map<String, Excerpts.Extraction> = emptyMap())

    /**
     * The cards as shown, again each time the cache or the Outbox changes. The Hub's recalls, the many, are read again
     * only when the cache changes, so a rating waits for none of them. Computed on [Dispatchers.IO].
     */
    fun observe(): Flow<Cards> = feed.over(
        combine(
            items.observeItems(),
            db.cache().observeRecalls().distinctUntilChanged().map(::cached),
            db.outbox().observeRecalls().distinctUntilChanged().map(::own),
        ) { shown, cached, own -> cardsOf(shown, cached, own) },
    ) { cards, read -> cards.copy(feed = read) }.conflate().flowOn(Dispatchers.IO)

    /**
     * Queues the [rating] the user gave the card [cardId] at [at] in the review [round], in one transaction with finding
     * that the card is here and was not rated in that review yet. A rating the Hub refused is none: this one takes its place
     * in the Outbox, under a mutation_id of its own, as the Hub answers the one it refused as it did before (D41).
     */
    fun record(round: String, cardId: String, rating: Rating, at: Instant): Recorded {
        val id = recallId(round, cardId)
        val recorded = db.inTransaction {
            val queued = db.outbox().lastOf(RECALL, id)
            val refused = queued?.takeIf { it.state == TransferState.REJECTED.column }
            when {
                (queued != null && refused == null) || db.cache().get(RECALL, id) != null -> Recorded.ALREADY
                !items.shows(EntityRef(MutableEntity.ITEM, cardId)) -> Recorded.GONE
                else -> {
                    if (refused != null) db.outbox().remove(refused.seq)
                    val data = RecallData(cardId, rating, at.truncatedTo(ChronoUnit.MILLIS))
                    db.enqueue(CreateRecall(UUID.randomUUID().toString(), id, data), TransferState.PENDING)
                    Recorded.STORED
                }
            }
        }
        if (recorded == Recorded.STORED) afterCommit(wrote)
        return recorded
    }

    /** Forgets [refused], which the user read: a recall the Hub refused is never sent again, and has no other use. */
    fun dismiss(refused: RefusedRecalls) = db.inTransaction {
        for (row in db.outbox().inState(TransferState.REJECTED.column)) {
            if (row.entity == RECALL && row.seq in refused.seqs) db.outbox().remove(row.seq)
        }
    }

    suspend fun cited(evidence: List<Locator>): Cited = withContext(Dispatchers.IO) {
        val artifacts = evidence.mapNotNull(Excerpts::pageOf).distinct()
            .flatMap { db.cache().holding(EntityName.ARTIFACT.value, it) }.distinctBy { it.id }
            .map { wireJson.parseToJsonElement(it.data).jsonObject }
        Cited(snapshotsOf(artifacts), extractionsOf(artifacts))
    }

    /** The recalls the Outbox keeps, sent or not, and those the Hub refused. */
    private class Own(val counted: List<Recall>, val refused: List<RefusedRecalls>, val refusedOf: Map<String, List<RefusedRecall>>)

    private fun cached(rows: List<RecallRow>): List<Recall> =
        rows.mapNotNull { row -> runCatching { wireJson.decodeFromString(Recall.serializer(), row.json) }.getOrNull() }

    private fun own(rows: List<ItemLayer>): Own {
        val (refused, counted) = rows.partition { it.state == TransferState.REJECTED.column }
        return Own(
            counted.mapNotNull(::recallOf),
            refused.groupBy(::reasonOf, ItemLayer::seq).map { (reason, seqs) -> RefusedRecalls(reason, seqs) },
            refused.mapNotNull { row -> recallOf(row)?.let { it.itemId to RefusedRecall(it.id, reasonOf(row)) } }.groupBy({ it.first }, { it.second }),
        )
    }

    private fun recallOf(queued: ItemLayer): Recall? =
        (wireJson.decodeFromString(MutationSerializer, queued.json) as? CreateRecall)?.let { Recall(it.id, it.data.itemId, it.data.rating, it.data.at) }

    private fun reasonOf(refused: ItemLayer): RejectReason? =
        refused.result?.let { wireJson.decodeFromString(MutationResult.serializer(), it).decided().reason }

    private fun cardsOf(shown: List<UserData.ItemView>, cached: List<Recall>, own: Own): Cards {
        val known = cached.mapTo(HashSet(cached.size)) { it.id }
        val recalls = (cached + own.counted.filter { it.id !in known }).groupBy { it.itemId }
        return Cards(
            cards = shown.mapNotNull { item -> item.fieldsOf<FlashcardFields>(ItemKind.FLASHCARD)?.let { cardOf(item, it, recalls[item.id].orEmpty(), own.refusedOf[item.id].orEmpty()) } }
                .sortedBy { it.id },
            courses = shown.filter { it.kind == ItemKind.COURSE }.map { StudyCourse(it.id, it.title) },
            exams = shown.mapNotNull { item -> item.fieldsOf<ExamFields>(ItemKind.EXAM)?.let { examOf(item, it) } },
            refused = own.refused,
        )
    }

    private fun cardOf(item: UserData.ItemView, fields: FlashcardFields, recalls: List<Recall>, refused: List<RefusedRecall>) = StudyCard(
        id = item.id,
        front = item.title,
        explanation = (item.row[BODY] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() },
        courseId = fields.courseId,
        mcq = fields.mcq?.takeIf { it.answer in it.choices.indices },
        evidence = locatorsOf(fields.refs),
        recalls = recalls,
        refused = refused,
    )

    /** The Locators of a card's evidence_refs; one that does not read is left out rather than the card. */
    private fun locatorsOf(refs: JsonArray?): List<Locator> = refs.orEmpty()
        .flatMap { ((it as? JsonObject)?.get(LOCATORS) as? JsonArray).orEmpty() }
        .mapNotNull { locator -> (locator as? JsonObject)?.let { runCatching { Locator.read(it) }.getOrNull() } }

    private fun examOf(view: UserData.ItemView, fields: ExamFields): Exam {
        val days = AgendaList.itemOf(view)?.let { Agenda.entries(listOf(it), ALWAYS) }.orEmpty().map { it.days }
        return Exam(view.id, view.title, fields.courseId, days.minOfOrNull { it.first }, days.maxOfOrNull { it.last })
    }

    private inline fun <reified T : ItemFields> UserData.ItemView.fieldsOf(of: ItemKind): T? =
        if (kind == of) runCatching { typedFields() }.getOrNull() as? T else null

    companion object {
        private val RECALL = EntityName.RECALL.value
        private const val BODY = "body"
        private const val LOCATORS = "locators"
        private val ALWAYS = DateRange(LocalDate.MIN, LocalDate.MAX)

        /**
         * The id of the recall of [cardId] in the review [round], a UUIDv4 in form (D4): however often a card is rated in
         * one review, and whatever process rates it, it is one recall.
         */
        fun recallId(round: String, cardId: String): String {
            val hash = MessageDigest.getInstance("SHA-256").digest("$round/$cardId".toByteArray())
            hash[6] = ((hash[6].toInt() and 0x0f) or 0x40).toByte()
            hash[8] = ((hash[8].toInt() and 0x3f) or 0x80).toByte()
            val hex = hash.take(16).joinToString("") { "%02x".format(it) }
            return listOf(0..7, 8..11, 12..15, 16..19, 20..31).joinToString("-") { hex.substring(it) }
        }
    }
}
