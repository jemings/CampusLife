package campuslife.android.ui

import campuslife.android.agenda.AgendaList
import campuslife.android.campus.Campus
import campuslife.android.ui.HomeFixtures.course
import campuslife.android.ui.HomeFixtures.row
import campuslife.android.ui.HomeFixtures.seoul
import campuslife.android.ui.HomeFixtures.slot
import campuslife.wire.Agenda
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What home says at a moment (#15 decision 5): the class now or next, today's, the week's, and what is left to do. */
class HomeBoardTest {
    @Test
    fun `a week that crosses months counts its Monday to its Sunday`() {
        val course = course("자료구조", slot(listOf(1, 3, 7), "09:00", "10:15"))

        val board = at("2026-04-01T08:00", course)

        // 2026-03-30, 04-01 and 04-05.
        assertEquals(3, board.thisWeek)
        assertEquals(listOf(seoul("2026-04-01T09:00")), board.today.map { it.start })
    }

    @Test
    fun `Sunday is the last day of its week, and Monday begins the next`() {
        val course = course("자료구조", slot(listOf(7), "09:00", "10:15", from = "2026-04-05", until = "2026-04-05"))

        assertEquals(1, at("2026-04-05T23:59", course).thisWeek)
        assertEquals(0, at("2026-04-06T00:00", course).thisWeek)
    }

    @Test
    fun `today turns at midnight in Seoul, until when the board holds`() {
        val course = course("자료구조", slot(listOf(2), "09:00", "10:15"))

        val tuesday = at("2026-03-03T23:59", course)
        val wednesday = at("2026-03-04T00:00", course)

        assertEquals(1, tuesday.today.size)
        assertEquals(seoul("2026-03-04T00:00"), tuesday.until)
        assertEquals(0, wednesday.today.size)
        assertEquals(seoul("2026-03-05T00:00"), wednesday.until)
    }

    @Test
    fun `a class to come is next until it starts, on until it ends, and then gives way to the one after`() {
        val course = course("자료구조", slot(listOf(3), "09:00", "10:15"), slot(listOf(3), "13:00", "14:15"))

        val before = at("2026-03-04T08:59", course)
        assertEquals(seoul("2026-03-04T09:00"), before.next?.start)
        assertFalse(before.on)
        assertEquals(seoul("2026-03-04T09:00"), before.until)

        val during = at("2026-03-04T09:00", course)
        assertEquals(seoul("2026-03-04T09:00"), during.next?.start)
        assertTrue(during.on)
        assertEquals(seoul("2026-03-04T10:15"), during.until)

        val after = at("2026-03-04T10:15", course)
        assertEquals(seoul("2026-03-04T13:00"), after.next?.start)
        assertFalse(after.on)
        assertEquals(2, after.today.size)
    }

    @Test
    fun `a course with no class today has its next one on its day, this week or the next`() {
        val course = course("자료구조", slot(listOf(3), "09:00", "10:15"))

        assertEquals(seoul("2026-03-04T09:00"), at("2026-03-02T12:00", course).next?.start)
        assertEquals(seoul("2026-03-11T09:00"), at("2026-03-04T10:15", course).next?.start)
        assertEquals(seoul("2026-03-11T09:00"), at("2026-03-05T12:00", course).next?.start)
        assertEquals(0, at("2026-03-05T12:00", course).today.size)
    }

    @Test
    fun `the next class is found however far its term is, and none once its term is over`() {
        val course = course("자료구조", slot(listOf(2), "09:00", "10:15", from = "2026-09-01", until = "2026-12-15"))

        assertEquals(seoul("2026-09-01T09:00"), at("2026-03-04T12:00", course).next?.start)
        val over = at("2026-12-15T10:15", course)
        assertNull(over.next)
        assertTrue(over.hasCourses)
        assertEquals(seoul("2026-12-16T00:00"), over.until)
    }

    @Test
    fun `a slot of every year there is takes no longer than one of a term`() {
        val course = course("자료구조", slot(listOf(1, 2, 3, 4, 5, 6, 7), "09:00", "10:15", from = "0001-01-01", until = "9999-12-31"))

        val board = at("2026-03-04T12:00", course)

        assertEquals(seoul("2026-03-05T09:00"), board.next?.start)
        assertEquals(7, board.thisWeek)
    }

    @Test
    fun `the soonest class of all courses is next, and two slots of a course that start together are one class`() {
        val early = course("가나다", slot(listOf(3), "13:00", "14:15"), slot(listOf(3), "13:00", "15:00"))
        val late = course("라마바", slot(listOf(3), "15:00", "16:15"))

        val board = at("2026-03-04T12:00", late, early)

        assertEquals("가나다", board.next?.title)
        assertEquals(listOf("가나다", "라마바"), board.today.map { it.title })
        assertEquals(2, board.thisWeek)
    }

    @Test
    fun `of two classes going on the one that started last is shown, from its start to its end`() {
        val long = course("가나다", slot(listOf(3), "09:00", "12:00"))
        val inside = course("라마바", slot(listOf(3), "10:00", "11:00"))

        val alone = at("2026-03-04T09:30", long, inside)
        assertEquals("가나다", alone.next?.title)
        assertEquals(seoul("2026-03-04T10:00"), alone.until)

        val both = at("2026-03-04T10:30", long, inside)
        assertEquals("라마바", both.next?.title)
        assertTrue(both.on)
        assertEquals(seoul("2026-03-04T11:00"), both.until)

        val after = at("2026-03-04T11:00", long, inside)
        assertEquals("가나다", after.next?.title)
        assertEquals(seoul("2026-03-04T12:00"), after.until)
    }

    @Test
    fun `of two slots of a course that start together the longer stays, whichever comes first`() {
        val short = slot(listOf(3), "13:00", "14:15")
        val long = slot(listOf(3), "13:00", "15:00")

        for (slots in listOf(arrayOf(short, long), arrayOf(long, short))) {
            val board = at("2026-03-04T14:30", course("자료구조", *slots))

            assertEquals(seoul("2026-03-04T15:00"), board.next?.end)
            assertTrue(board.on)
            assertEquals(1, board.today.size)
        }
    }

    @Test
    fun `a slot in another zone falls on its day in Seoul, and one in a zone unknown here is left out`() {
        // Sunday 19:00 in New York is Monday 09:00 in Seoul, in the winter.
        val abroad = course("화상 강의", slot(listOf(7), "19:00", "20:00", tz = "America/New_York", from = "2026-01-01"))
        val nowhere = course("없는 곳", slot(listOf(1), "09:00", "10:00", tz = "Nowhere/Land"))

        val monday = at("2026-02-02T08:00", abroad, nowhere)

        assertEquals(listOf("화상 강의"), monday.today.map { it.title })
        assertEquals(seoul("2026-02-02T09:00"), monday.next?.start)
        assertEquals(1, monday.thisWeek)
    }

    @Test
    fun `with no course and no Item there is nothing, and that is no fault`() {
        val board = at("2026-03-04T12:00")

        assertFalse(board.hasCourses)
        assertNull(board.next)
        assertEquals(0, board.thisWeek + board.remaining + board.today.size)
    }

    @Test
    fun `what is left to do counts each Item that takes a check and has none, once`() {
        val agenda = AgendaList(
            mapOf(
                AgendaList.Bucket.PAST to listOf(row("a", ItemKind.ASSIGNMENT, null)),
                AgendaList.Bucket.TODAY to listOf(
                    row("b", ItemKind.OPPORTUNITY, Progress.PLANNED, Agenda.Role.OPENS),
                    row("c", ItemKind.TASK, Progress.COMPLETED),
                    row("d", ItemKind.TASK, Progress.CANCELLED),
                    row("e", ItemKind.EVENT, null),
                ),
                AgendaList.Bucket.LATER to listOf(row("b", ItemKind.OPPORTUNITY, Progress.PLANNED, Agenda.Role.DUE)),
                AgendaList.Bucket.UNDATED to listOf(row("f", ItemKind.TASK, Progress.IN_PROGRESS, role = null)),
            ),
        )

        val board = HomeBoard.of(Campus.Timetable(emptyList(), emptyList()), agenda, seoul("2026-03-04T12:00"))

        // a, b and f.
        assertEquals(3, board.remaining)
    }

    private fun at(local: String, vararg courses: Campus.Course): HomeBoard = HomeFixtures.board(local, *courses)
}
