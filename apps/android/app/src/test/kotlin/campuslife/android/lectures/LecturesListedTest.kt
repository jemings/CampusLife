package campuslife.android.lectures

import campuslife.android.data.FeedRead
import campuslife.wire.wireJson
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The order of the lectures, and what the Hub's processing_summary says of a session's note (#179). */
class LecturesListedTest {
    private fun lecture(id: String, date: String?, course: String?, title: String = id) = Lecture(id, title, date?.let(LocalDate::parse), course)

    @Test
    fun `lectures are by course in the order of their titles, the latest first, and those of no course here last`() {
        val lectures = listOf(
            lecture("a", "2026-03-02", "c2"),
            lecture("b", "2026-03-09", "c2"),
            lecture("c", null, "c2"),
            lecture("d", "2026-03-04", "c1"),
            lecture("e", "2026-03-05", null),
            lecture("f", "2026-03-06", "gone"),
            lecture("h", "2026-03-09", "c2", title = "a"),
        )

        val list = LectureList.of(lectures, mapOf("c1" to "운영체제", "c2" to "자료구조"), FeedRead.WHOLE)

        assertEquals(listOf("운영체제", "자료구조", null), list.courses.map { it.title })
        assertEquals(listOf(listOf("d"), listOf("h", "b", "a", "c"), listOf("f", "e")), list.courses.map { course -> course.lectures.map { it.id } })
    }

    @Test
    fun `the latest note is one made after the one read, and none while the feed is read again`() {
        fun latest(current: NoteVersion?, read: FeedRead, purged: Boolean = false) =
            LectureDetail("s1", lecture = null, current = current, read = read).latestAfter(note("b", 5), purged)

        for (read in listOf(FeedRead.WHOLE, FeedRead.UNKNOWN)) {
            assertEquals(note("c", 6), latest(note("c", 6), read))
            assertEquals("made at once, the greater id", note("c", 5), latest(note("c", 5), read))
            for (other in listOf(note("b", 5), note("a", 5), note("c", 4), null)) assertNull("$read $other", latest(other, read))
        }
        assertNull(latest(note("c", 6), FeedRead.AGAIN))
    }

    @Test
    fun `after a purge the latest note is any that is left, once all was read`() {
        fun left(current: NoteVersion?, read: FeedRead) =
            LectureDetail("s1", lecture = null, current = current, read = read).latestAfter(note("b", 5), purged = true)

        assertEquals(note("a", 4), left(note("a", 4), FeedRead.WHOLE))
        assertNull(left(null, FeedRead.WHOLE))
        assertNull(left(note("a", 4), FeedRead.AGAIN))
        assertNull(left(note("a", 4), FeedRead.UNKNOWN))
    }

    /** #236 decision 7. One in the trash is known to be there, whatever of the feed is here; one that is not here, only once all is. */
    @Test
    fun `no card is made of a lecture that is gone, nor of a note that is not the current one, and why is told`() {
        fun why(gone: Boolean = false, trashed: Boolean = false, read: FeedRead = FeedRead.WHOLE, of: NoteVersion? = note("b", 5)): NoCards? {
            val lecture = lecture("s1", "2026-03-02", null).takeUnless { gone || trashed }
            return LectureDetail("s1", lecture, trashed, current = note("b", 5), read = read).noCardsOf(of)
        }

        assertNull(why())
        assertEquals(NoCards.SESSION, why(gone = true))
        assertEquals(NoCards.EARLIER, why(of = note("a", 4)))
        for (read in listOf(FeedRead.UNKNOWN, FeedRead.AGAIN)) {
            assertEquals(NoCards.FEED, why(read = read))
            assertEquals(NoCards.FEED, why(gone = true, read = read))
            assertEquals(NoCards.SESSION, why(trashed = true, read = read))
        }
    }

    private fun note(id: String, day: Int) = NoteVersion(id, "ab".repeat(32), Instant.parse("2026-03-0${day}T05:00:00Z"))

    private fun status(summary: String?, hasNote: Boolean = false) =
        NoteStatus.of(summary?.let { wireJson.parseToJsonElement(it).jsonObject }, hasNote)

    @Test
    fun `a note is being made while a job of it waits, runs or is to be tried again`() {
        for (state in listOf("pending", "running", "retry_wait")) {
            assertEquals(state, NoteStatus.Making, status("""{"$state":1,"failed":2,"blocked":1}"""))
            assertEquals(state, NoteStatus.Making, status("""{"$state":1}""", hasNote = true))
        }
    }

    @Test
    fun `with nothing going on, what stopped is told by its reasons, and before what failed`() {
        val blocked = """{"pending":0,"blocked":2,"failed":1,"blocked_reasons":{"policy_blocked":1,"budget_blocked":1}}"""

        assertEquals(NoteStatus.Blocked(listOf("budget_blocked", "policy_blocked")), status(blocked))
        assertEquals(NoteStatus.Blocked(emptyList()), status("""{"blocked":1}"""))
        assertEquals(NoteStatus.Failed, status("""{"failed":1}"""))
        assertEquals(NoteStatus.None, status("""{"done":3}"""))
        assertEquals(NoteStatus.None, status(null))
    }

    /** The summary counts the jobs of every note of the session: what is blocked may be of another. */
    @Test
    fun `with a note here nothing that stopped is told`() {
        assertEquals(NoteStatus.None, status("""{"blocked":1,"failed":1,"blocked_reasons":{"budget_blocked":1}}""", hasNote = true))
    }
}
