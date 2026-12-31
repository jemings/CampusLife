package campuslife.android.data

import campuslife.android.agenda.AgendaList
import campuslife.android.cards.Cards
import campuslife.android.cards.Exam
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
import campuslife.wire.Rating
import campuslife.wire.Recall
import campuslife.wire.RecallData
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The seam of card reviews (#66): the cards with every recall that counts, and [record], which makes one more. A recall
 * is only ever created (decision 2), and no schedule is stored: it is computed from the recalls.
 */
class Recalls(private val owner: OwnerDevice, private val items: UserData) {
    private val db = owner.db

    /** What became of a rating. */
    enum class Recorded {
        STORED,

        /** The card was rated in that review before: one press counts, and this one stored nothing. */
        ALREADY,

        /** The card is not here any more, and nothing was stored. */
        GONE,
    }

    /** What the snapshots a card's evidence cites were fetched as, and their extractions, by sha256. */
    data class Cited(val snapshots: Map<String, Snapshot> = emptyMap(), val extractions: Map<String, Excerpts.Extraction> = emptyMap())

    /** The cards as shown, again each time the rows change. Computed on [Dispatchers.IO]. */
    fun observe(): Flow<Cards> = combine(items.observeItems(), db.cache().observeRecalls().distinctUntilChanged().decoded(), ::cardsOf)
        .conflate().flowOn(Dispatchers.IO)

    /**
     * Stores the [rating] the user gave the card [cardId] at [at] in the review [round], in one transaction with finding
     * that the card is here and was not rated in that review yet.
     */
    fun record(round: String, cardId: String, rating: Rating, at: Instant): Recorded {
        val id = recallId(round, cardId)
        return owner.write {
            when {
                db.cache().get(EntityName.RECALL.value, id) != null -> Recorded.ALREADY
                !items.shows(EntityRef(MutableEntity.ITEM, cardId)) -> Recorded.GONE
                else -> {
                    apply(CreateRecall(UUID.randomUUID().toString(), id, RecallData(cardId, rating, at.truncatedTo(ChronoUnit.MILLIS))))
                    Recorded.STORED
                }
            }
        }
    }

    suspend fun cited(evidence: List<Locator>): Cited = withContext(Dispatchers.IO) {
        val artifacts = evidence.mapNotNull(Excerpts::pageOf).distinct()
            .flatMap { db.cache().holding(EntityName.ARTIFACT.value, it) }.distinctBy { it.id }
            .map { wireJson.parseToJsonElement(it.data).jsonObject }
        Cited(snapshotsOf(artifacts), extractionsOf(artifacts))
    }

    /** The recalls of the rows. A recall never changes, so each is decoded once: a rating adds one to the many there are. */
    private fun Flow<List<RecallRow>>.decoded(): Flow<List<Recall>> = flow {
        var known = emptyMap<String, Recall?>()
        collect { rows ->
            known = rows.associate { row ->
                row.id to if (row.id in known) known[row.id] else runCatching { wireJson.decodeFromString(Recall.serializer(), row.json) }.getOrNull()
            }
            emit(known.values.filterNotNull())
        }
    }

    private fun cardsOf(shown: List<UserData.ItemView>, made: List<Recall>): Cards {
        val recalls = made.groupBy { it.itemId }
        return Cards(
            cards = shown.mapNotNull { item -> item.fieldsOf<FlashcardFields>(ItemKind.FLASHCARD)?.let { cardOf(item, it, recalls[item.id].orEmpty()) } }
                .sortedBy { it.id },
            courses = shown.filter { it.kind == ItemKind.COURSE }.map { StudyCourse(it.id, it.title) },
            exams = shown.mapNotNull { item -> item.fieldsOf<ExamFields>(ItemKind.EXAM)?.let { examOf(item, it) } },
        )
    }

    private fun cardOf(item: UserData.ItemView, fields: FlashcardFields, recalls: List<Recall>) = StudyCard(
        id = item.id,
        front = item.title,
        explanation = (item.row[BODY] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() },
        courseId = fields.courseId,
        mcq = fields.mcq?.takeIf { it.answer in it.choices.indices },
        evidence = locatorsOf(fields.refs),
        recalls = recalls,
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
