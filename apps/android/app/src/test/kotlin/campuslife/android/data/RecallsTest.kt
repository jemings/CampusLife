package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.cards.Cards
import campuslife.android.cards.StudyCard
import campuslife.android.data.Recalls.Recorded
import campuslife.wire.CreateRecall
import campuslife.wire.Locator
import campuslife.wire.Mutation
import campuslife.wire.Rating
import campuslife.wire.RecallData
import campuslife.wire.isUuid
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The recalls of a card, and the one schedule they give it (#66 decisions 2, 4 and 6). */
@RunWith(AndroidJUnit4::class)
class RecallsTest {
    private val db = memoryDatabase()
    private val items = UserData(db)
    private val recalls = Recalls(db)

    @Before
    fun open() = db.cache().put(HubRows.flashcard(1, "스택은?"))

    @After
    fun close() = db.close()

    @Test
    fun `a rating is one recall, and counts at once`() {
        assertNull(card().schedule)

        assertEquals(Recorded.STORED, recalls.record(ROUND, CARD, Rating.GOOD, Instant.parse("2026-03-04T01:00:00.123456Z")))

        val queued = db.applied().single() as CreateRecall
        // Milliseconds, as every instant on the wire (D11).
        assertEquals(RecallData(CARD, Rating.GOOD, Instant.parse("2026-03-04T01:00:00.123Z")), queued.data)
        assertTrue(queued.id, UUID_V4.matches(queued.id))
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
    }

    @Test
    fun `two presses at one moment, on two threads, count once`() {
        val threads = Executors.newFixedThreadPool(2)
        try {
            val both = threads.invokeAll(List(2) { Callable { recalls.record(ROUND, CARD, Rating.AGAIN, NOW) } }).map { it.get() }

            assertEquals(setOf(Recorded.STORED, Recorded.ALREADY), both.toSet())
            assertEquals(1, db.applied().size)
        } finally {
            threads.shutdown()
        }
    }

    /** What came from another store, a restored one say, holds the recall and none of its Mutation. */
    @Test
    fun `a card whose recall is here without its Mutation is rated in that review already`() {
        db.cache().put(HubRows.recall(51, 1, "good", "2026-03-04T01:00:00.000Z").let { it.copy(id = Recalls.recallId(ROUND, CARD), data = it.data.replace(it.id, Recalls.recallId(ROUND, CARD))) })

        assertEquals(Recorded.ALREADY, recalls.record(ROUND, CARD, Rating.AGAIN, NOW))

        assertEquals(1L to 0L, card().schedule?.let { it.reps to it.lapses })
    }

    @Test
    fun `a card deleted, purged or never here takes no rating, and nothing is stored`() {
        db.cache().put(HubRows.flashcard(2, "큐는?", deleted = true))
        db.cache().remove("item", CARD)

        for (gone in listOf(CARD, HubRows.id(2), HubRows.id(3))) assertEquals(Recorded.GONE, recalls.record(ROUND, gone, Rating.GOOD, NOW))

        assertEquals(emptyList<Mutation>(), db.applied())
        assertEquals(emptyList<StudyCard>(), cards().cards)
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

    private companion object {
        const val ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a61"
        const val OTHER_ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a62"
        val CARD = HubRows.id(1)
        val BLOB = "ab".repeat(32)

        /** Wednesday 10:00 in Seoul. */
        val NOW: Instant = Instant.parse("2026-03-04T01:00:00Z")
        val UUID_V4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    }
}
