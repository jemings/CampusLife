package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.cards.Cards
import campuslife.android.cards.RefusedRecalls
import campuslife.android.cards.StudyCard
import campuslife.android.data.Recalls.Recorded
import campuslife.android.data.SyncStoreTest.MovingClock
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.CreateRecall
import campuslife.wire.EntityName
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Rating
import campuslife.wire.RecallData
import campuslife.wire.RejectReason
import campuslife.wire.isUuid
import campuslife.wire.wireJson
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The recalls this phone makes and those of the Hub, and the one schedule they give a card (#66 decisions 2, 4 and 6). */
@RunWith(AndroidJUnit4::class)
class RecallsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var db: CampusLifeDatabase
    private lateinit var items: UserData
    private lateinit var sync: SyncStore
    private lateinit var recalls: Recalls
    private var wrote = 0

    @Before
    fun open() {
        val clock = MovingClock(NOW)
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        items = UserData(db)
        sync = SyncStore(db, BlobFiles(folder.newFolder()), clock, HubCopies(folder.newFolder(), clock))
        sync.knowHub(HUB, EPOCH)
        recalls = Recalls(db, items, sync.feed) { wrote++ }
        db.cache().put(HubRows.flashcard(1, "스택은?"))
    }

    @After
    fun close() = db.close()

    @Test
    fun `a rating is one create of a recall in the Outbox, and counts at once with no Hub`() {
        assertNull(card().schedule)

        assertEquals(Recorded.STORED, recalls.record(ROUND, CARD, Rating.GOOD, Instant.parse("2026-03-04T01:00:00.123456Z")))

        val queued = wireJson.decodeFromString(MutationSerializer, pending().single().body) as CreateRecall
        // Milliseconds, as every instant on the wire (D11).
        assertEquals(RecallData(CARD, Rating.GOOD, Instant.parse("2026-03-04T01:00:00.123Z")), queued.data)
        assertTrue(queued.id, UUID_V4.matches(queued.id))
        assertEquals(1, wrote)
        assertEquals(listOf(queued.id), card().recalls.map { it.id })
        assertEquals(LocalDate.of(2026, 3, 5), card().schedule?.nextOn)
    }

    @Test
    fun `a card rated twice in one review counts once, by the first, and again in another`() {
        assertEquals(Recorded.STORED, recalls.record(ROUND, CARD, Rating.AGAIN, NOW))
        assertEquals(Recorded.ALREADY, recalls.record(ROUND, CARD, Rating.AGAIN, NOW.plusMillis(200)))
        assertEquals(1L, card().lapses)

        assertEquals(Recorded.STORED, recalls.record(OTHER_ROUND, CARD, Rating.AGAIN, NOW.plusSeconds(60)))
        assertEquals(2L, card().lapses)
        assertEquals(2, wrote)
    }

    @Test
    fun `two presses at one moment, on two threads, count once`() {
        val threads = Executors.newFixedThreadPool(2)
        try {
            val both = threads.invokeAll(List(2) { Callable { recalls.record(ROUND, CARD, Rating.AGAIN, NOW) } }).map { it.get() }

            assertEquals(setOf(Recorded.STORED, Recorded.ALREADY), both.toSet())
            assertEquals(1, pending().size)
        } finally {
            threads.shutdown()
        }
    }

    @Test
    fun `a recall the Hub sends back counts once with this phone's own, and one from another device with it`() {
        recalls.record(ROUND, CARD, Rating.GOOD, NOW)
        val own = pending().single()
        val mine = HubRows.recall(51, 1, "good", "2026-03-04T01:00:00.000Z").let { it.copy(id = own.entityId, data = it.data.replace(it.id, own.entityId)) }
        sync.onResults(listOf(MutationResult(own.mutationId, MutationOutcome.APPLIED)))
        assertEquals(1, card().recalls.size)

        page(mine, HubRows.recall(50, 1, "again", "2026-03-01T01:00:00.000Z"))

        assertEquals(TransferState.SETTLED.column, db.outbox().byMutationId(own.mutationId)?.state)
        assertEquals(setOf(own.entityId, HubRows.id(50)), card().recalls.map { it.id }.toSet())
        assertEquals(1L to 1L, card().schedule?.let { it.lapses to it.reps })
        // The Hub gave the card back to a phone that already counted that press: it still counts it once.
        assertEquals(Recorded.ALREADY, recalls.record(ROUND, CARD, Rating.AGAIN, NOW))
    }

    @Test
    fun `a card deleted, purged or never here takes no rating, and nothing is queued`() {
        db.cache().put(HubRows.flashcard(2, "큐는?", deleted = true))
        db.cache().remove("item", CARD)

        for (gone in listOf(CARD, HubRows.id(2), HubRows.id(3))) assertEquals(Recorded.GONE, recalls.record(ROUND, gone, Rating.GOOD, NOW))

        assertEquals(0, pending().size)
        assertEquals(0, wrote)
        assertEquals(emptyList<StudyCard>(), cards().cards)
    }

    @Test
    fun `a recall the Hub refused does not count, is told by its reason, and is forgotten once read`() {
        db.cache().put(HubRows.flashcard(2, "큐는?"))
        recalls.record(ROUND, CARD, Rating.GOOD, NOW)
        recalls.record(ROUND, HubRows.id(2), Rating.GOOD, NOW)
        recalls.record(OTHER_ROUND, HubRows.id(2), Rating.AGAIN, NOW)
        items.create(ItemData(kind = ItemKind.COURSE, title = "자료구조", fields = JsonObject(emptyMap())))
        val sent = pending()
        val reasons = listOf(RejectReason.SCHEMA, RejectReason.LINK_TARGET_MISSING, RejectReason.SCHEMA, RejectReason.SCHEMA)
        sync.onResults(sent.zip(reasons) { row, reason -> MutationResult(row.mutationId, MutationOutcome.REJECTED, reason = reason) })

        assertEquals(listOf(0, 0), cards().cards.map { it.recalls.size })
        val refused = cards().refused
        assertEquals(mapOf(RejectReason.SCHEMA to listOf(sent[0].seq, sent[2].seq), RejectReason.LINK_TARGET_MISSING to listOf(sent[1].seq)), refused.associate { it.reason to it.seqs })

        recalls.dismiss(refused.first { it.reason == RejectReason.SCHEMA })

        assertEquals(listOf(RefusedRecalls(RejectReason.LINK_TARGET_MISSING, listOf(sent[1].seq))), cards().refused)
        // What else the Hub refused is not this screen's to forget.
        assertEquals(listOf(sent[1].seq, sent[3].seq), db.outbox().inState(TransferState.REJECTED.column).map { it.seq })
    }

    @Test
    fun `a recall the Hub took and has not sent back yet stays, and takes no other`() {
        recalls.record(ROUND, CARD, Rating.GOOD, NOW)
        val own = pending().single()
        sync.onResults(listOf(MutationResult(own.mutationId, MutationOutcome.APPLIED)))

        assertEquals(Recorded.ALREADY, recalls.record(ROUND, CARD, Rating.AGAIN, NOW))

        assertEquals(TransferState.ACKED.column, db.outbox().byMutationId(own.mutationId)?.state)
        assertEquals(0, pending().size)
    }

    /** One recall of an id is kept: moved to another Hub, the refused one would be sent again beside the one in its place. */
    @Test
    fun `a card whose recall the Hub refused is rated again in the same review, in the place of the one refused`() {
        recalls.record(ROUND, CARD, Rating.AGAIN, NOW.plus(Duration.ofDays(2)))
        val refused = pending().single()
        sync.onResults(listOf(MutationResult(refused.mutationId, MutationOutcome.REJECTED, reason = RejectReason.SCHEMA)))

        assertEquals(Recorded.STORED, recalls.record(ROUND, CARD, Rating.GOOD, NOW))

        val again = pending().single()
        assertEquals(refused.entityId, again.entityId)
        assertNotEquals("the Hub answers a Mutation it refused as it did", refused.mutationId, again.mutationId)
        assertEquals(RecallData(CARD, Rating.GOOD, NOW), (wireJson.decodeFromString(MutationSerializer, again.body) as CreateRecall).data)
        assertEquals(emptyList<RefusedRecalls>(), cards().refused)
        assertEquals(1L to 0L, card().schedule?.let { it.reps to it.lapses })
        assertEquals(Recorded.ALREADY, recalls.record(ROUND, CARD, Rating.AGAIN, NOW))
    }

    /** D24: the cache goes, and what this phone made goes to the restored Hub again; the card's day does not move meanwhile. */
    @Test
    fun `after the Hub's epoch changed a recall is sent again, and counts once its card is here`() {
        recalls.record(ROUND, CARD, Rating.GOOD, NOW)
        val own = pending().single()
        sync.onResults(listOf(MutationResult(own.mutationId, MutationOutcome.APPLIED)))
        page()

        sync.epochChanged(EPOCH_2)

        assertEquals(FeedRead.AGAIN to 0, cards().let { it.feed to it.cards.size })
        assertEquals(listOf(own.mutationId to own.body), pending().map { it.mutationId to it.body })
        page(HubRows.flashcard(1, "스택은?"), epoch = EPOCH_2)
        assertEquals(FeedRead.WHOLE, cards().feed)
        assertEquals(LocalDate.of(2026, 3, 5), card().schedule?.nextOn)
    }

    @Test
    fun `a card is read with its answer, its evidence and its course, and fields that do not read leave out themselves alone`() {
        val refs = """[{"key":"1","locators":[{"v":1,"kind":"pdf_page","blob":"$BLOB","page":3},{"v":1,"kind":"pdf_page"}]},{"key":"2"}]"""
        db.cache().put(HubRows.course(10, "자료구조"))
        db.cache().put(HubRows.flashcard(1, "스택은?", course = 10, explanation = "마지막에 넣은 것", mcq = """{"choices":["FIFO","LIFO"],"answer":1}""", refs = refs))
        db.cache().put(HubRows.flashcard(2, "큐는?", mcq = """{"choices":["FIFO","LIFO"],"answer":2}"""))
        db.cache().put(HubRows.flashcard(3, "트리는?", mcq = """{"choices":"FIFO"}"""))

        val read = cards()

        val card = read.cards.first()
        assertEquals("마지막에 넣은 것", card.explanation)
        assertEquals("LIFO", card.mcq?.let { it.choices[it.answer.toInt()] })
        assertEquals(HubRows.id(10), card.courseId)
        assertEquals(listOf(3L), card.evidence.map { (it as Locator.PdfPage).page })
        assertNull("an answer past its choices is none", read.cards.first { it.id == HubRows.id(2) }.mcq)
        assertEquals(listOf(CARD, HubRows.id(2)), read.cards.map { it.id })
    }

    @Test
    fun `an exam is on the days the agenda gives it`() {
        // 23:30 in Seoul, and one without a date.
        db.cache().put(HubRows.exam(20, "중간", course = 10, startsAt = "2026-04-20T14:30:00.000Z"))
        db.cache().put(HubRows.exam(21, "기말", course = 10))

        assertEquals(
            mapOf("중간" to (LocalDate.of(2026, 4, 20) to LocalDate.of(2026, 4, 20)), "기말" to (null to null)),
            cards().exams.associate { it.title to (it.day to it.lastDay) },
        )
    }

    @Test
    fun `the id of a recall is of its review and its card`() {
        assertEquals(Recalls.recallId(ROUND, CARD), Recalls.recallId(ROUND, CARD))
        assertNotEquals(Recalls.recallId(ROUND, CARD), Recalls.recallId(OTHER_ROUND, CARD))
        assertNotEquals(Recalls.recallId(ROUND, CARD), Recalls.recallId(ROUND, HubRows.id(2)))
        for (at in 1..200) assertTrue(Recalls.recallId(ROUND, HubRows.id(at)).let { isUuid(it) && UUID_V4.matches(it) })
    }

    private fun cards(): Cards = runBlocking { recalls.observe().first() }

    private fun card(): StudyCard = cards().cards.single { it.id == CARD }

    /** What waits to be sent, in the order made. */
    private fun pending(): List<OutboxRow> = db.outbox().inState(TransferState.PENDING.column)

    private var since = 0L

    private fun page(vararg rows: CachedRow, epoch: String = EPOCH) {
        val changes = rows.map { Change(EntityName(it.entity), it.id, it.rev, deleted = false, data = wireJson.parseToJsonElement(it.data).jsonObject) }
        sync.beginPull()
        sync.applyPage(ChangesPage(HUB, epoch, changes, nextSince = ++since, hasMore = false))
    }

    private companion object {
        const val HUB = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
        const val EPOCH_2 = "1e2d3c4b-5a69-4788-9a0b-c1d2e3f4a5b6"
        const val ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a61"
        const val OTHER_ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a62"
        val CARD = HubRows.id(1)
        val BLOB = "ab".repeat(32)

        /** Wednesday 10:00 in Seoul. */
        val NOW: Instant = Instant.parse("2026-03-04T01:00:00Z")
        val UUID_V4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    }
}
