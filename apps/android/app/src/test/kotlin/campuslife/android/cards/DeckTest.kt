package campuslife.android.cards

import campuslife.wire.Rating
import campuslife.wire.Recall
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is due, in what order a review goes, and what each answer does to a card's next day (#66 decisions 4 and 8). */
class DeckTest {
    @Test
    fun `a card is due from the day its recalls say, one never recalled at once, and one with no day to come never`() {
        val good = card("a", good("2026-03-02T01:00:00Z"))
        assertEquals(LocalDate.of(2026, 3, 3), good.schedule?.nextOn)

        assertFalse(good.due(LocalDate.of(2026, 3, 2)))
        assertTrue(good.due(LocalDate.of(2026, 3, 3)))
        assertTrue(good.due(LocalDate.of(2026, 3, 9)))
        assertTrue(card("b").due(TODAY))
        val never = card("c", Recall("r", "c", Rating.GOOD, Instant.parse("9999-12-31T14:00:00Z")))
        assertNull(never.schedule?.nextOn)
        assertFalse(never.due(LocalDate.of(9999, 12, 31)))
    }

    /** 23:59 and 00:01 in Seoul are both 14 to 16 o'clock UTC of one day. */
    @Test
    fun `the day of a recall is Seoul's`() {
        assertEquals(LocalDate.of(2026, 3, 3), card("a", good("2026-03-02T14:59:00Z")).schedule?.nextOn)
        assertEquals(LocalDate.of(2026, 3, 4), card("a", good("2026-03-02T15:01:00Z")).schedule?.nextOn)
    }

    @Test
    fun `what each answer does is as its recall would be counted, and a pass before the day moves nothing`() {
        // Due on 3/2 again, after a first pass on 3/1: the second pass goes 6 days.
        val due = card("a", good("2026-03-01T01:00:00Z"))
        val today = LocalDate.of(2026, 3, 2)
        assertEquals(listOf(3, 8, 8, 8), Rating.entries.map { due.after(it, today).nextOn?.dayOfMonth })

        val early = card("a", good("2026-03-01T01:00:00Z"), good("2026-03-02T01:00:00Z"))
        for (pass in listOf(Rating.HARD, Rating.GOOD, Rating.EASY)) assertEquals(early.schedule, early.after(pass, LocalDate.of(2026, 3, 5)))
        assertEquals(LocalDate.of(2026, 3, 6), early.after(Rating.AGAIN, LocalDate.of(2026, 3, 5)).nextOn)
    }

    @Test
    fun `the due are listed the longest due first and the new last, and the wrong the most often first`() {
        val cards = listOf(
            card("a"),
            card("b", again("2026-03-02T01:00:00Z")),
            card("c", again("2026-03-01T01:00:00Z"), again("2026-03-01T02:00:00Z")),
            card("d", good("2026-03-04T00:00:00Z")),
        )

        val deck = Deck(Cards(cards), TODAY)

        assertEquals(listOf("c", "b", "a"), deck.due.map { it.id })
        assertEquals(listOf("c" to 2L, "b" to 1L), deck.wrong.map { it.id to it.lapses })
        assertEquals(LocalDate.of(2026, 3, 5), deck.nextOn)
        assertEquals(3, deck.dueInAll)
    }

    /** The clock was ahead as the card was reviewed, and is right again on 3/4: from 3/6 in Seoul on, a recall is of a day to come. */
    @Test
    fun `a review dated ahead leaves its card due until that day comes, and counts from then on`() {
        val cards = Cards(listOf(card("a", good("2026-03-01T01:00:00Z"), good("2026-03-05T15:00:00Z"))))

        assertEquals(LocalDate.of(2026, 3, 2), Deck(cards, LocalDate.of(2026, 3, 4)).due.single().schedule?.nextOn)
        assertEquals(emptyList<StudyCard>(), Deck(cards, LocalDate.of(2026, 3, 6)).due)
    }

    /** Midnight may pass between a review and the look at it, and a clock is a little off. */
    @Test
    fun `a review dated tomorrow counts`() {
        val cards = Cards(listOf(card("a", good("2026-03-01T01:00:00Z"), good("2026-03-05T14:59:59Z"))))

        assertEquals(emptyList<StudyCard>(), Deck(cards, LocalDate.of(2026, 3, 4)).due)
    }

    @Test
    fun `a review goes by id, over the due or over every card, of a course or of all`() {
        val cards = listOf(card("a", course = DS), card("b", good("2026-03-04T00:00:00Z"), course = DS), card("c", course = LA), card("d", course = DS))
        val deck = Deck(Cards(cards), TODAY)

        assertEquals(listOf("a", "c", "d"), walk(deck, null, every = false))
        assertEquals(listOf("a", "d"), walk(deck, DS, every = false))
        assertEquals(listOf("a", "b", "d"), walk(deck, DS, every = true))
        assertEquals(3, deck.left(DS, every = true, from = "a"))
        assertEquals(1, deck.left(DS, every = false, from = "d"))
        // The one asked about counts though it is not due any more, as after midnight or another device's review.
        assertEquals(2, deck.left(DS, every = false, from = "b"))
    }

    @Test
    fun `a course lists its own, and one that is gone lists all`() {
        val cards = listOf(card("a", course = DS), card("b", course = LA))
        val courses = listOf(StudyCourse(LA, "선형대수"), StudyCourse(DS, "자료구조"), StudyCourse("none", "카드 없는 과목"))

        val chosen = Deck(Cards(cards, courses), TODAY, DS)
        assertEquals(listOf("a"), chosen.due.map { it.id })
        assertEquals(2, chosen.dueInAll)
        assertEquals(listOf("선형대수", "자료구조"), chosen.courses.map { it.title })

        val gone = Deck(Cards(cards, courses.take(1)), TODAY, DS)
        assertNull(gone.course)
        assertEquals(listOf("a", "b"), gone.due.map { it.id })
    }

    @Test
    fun `the exams of today and later are listed by day, those without one last, and past ones not`() {
        val exams = listOf(
            Exam("undated", "기말", DS, null),
            Exam("later", "중간", LA, LocalDate.of(2026, 4, 20)),
            Exam("today", "퀴즈", DS, TODAY),
            Exam("going", "실기", DS, TODAY.minusDays(1), lastDay = TODAY),
            Exam("past", "지난 퀴즈", DS, TODAY.minusDays(1)),
        )
        val cards = listOf(card("a", course = DS), card("b", good("2026-03-04T00:00:00Z"), course = DS))

        val deck = Deck(Cards(cards, exams = exams), TODAY)

        assertEquals(listOf("going" to 2, "today" to 2, "later" to 0, "undated" to 2), deck.exams.map { (exam, count) -> exam.id to count })
    }

    private fun walk(deck: Deck, course: String?, every: Boolean): List<String> =
        generateSequence(deck.next(course, every)) { deck.next(course, every, after = it.id) }.map { it.id }.toList()

    private var recalls = 0

    private fun card(id: String, vararg recalls: Recall, course: String? = null) =
        StudyCard(id, "front of $id", null, course, null, emptyList(), recalls.toList())

    private fun good(at: String) = Recall("recall ${++recalls}", "", Rating.GOOD, Instant.parse(at))

    private fun again(at: String) = Recall("recall ${++recalls}", "", Rating.AGAIN, Instant.parse(at))

    private companion object {
        val TODAY: LocalDate = LocalDate.of(2026, 3, 4)
        const val DS = "course ds"
        const val LA = "course la"
    }
}
