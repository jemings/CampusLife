package campuslife.android.lectures

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What is open on "강의", by what the user did and was shown (#179). */
class OpenLectureTest {
    private val none: OpenLecture? = null
    private val session = OpenLecture("s1", "3주차")
    private val reading = session.copy(note = NOTE)
    private val paged = reading.copy(material = OpenMaterial("m1", "슬라이드.pdf", Place.Page(6)))

    @Test
    fun `a lecture opens with nothing chosen in it, over whatever was open`() {
        assertEquals(session, none.after(LectureEvent.Opened("s1", "3주차")))
        assertEquals(OpenLecture("s2", "4주차"), paged.after(LectureEvent.Opened("s2", "4주차")))
    }

    @Test
    fun `back closes the material, then the lecture, and then has nothing to close`() {
        val once = paged.after(LectureEvent.Back)
        val twice = once.after(LectureEvent.Back)

        assertEquals(reading, once)
        assertNull(twice)
        assertNull(twice.after(LectureEvent.Back))
    }

    @Test
    fun `the lectures are gone back to from a material at once`() = assertNull(paged.after(LectureEvent.Left))

    @Test
    fun `the note first shown is the one read, and one made since does not take its place`() {
        val first = session.after(LectureEvent.NoteShown("s1", NOTE))

        assertEquals(reading, first)
        assertEquals(reading, first.after(LectureEvent.NoteShown("s1", NEWER)))
    }

    @Test
    fun `a note that came for a lecture left since is not of the one open`() {
        assertEquals(session, session.after(LectureEvent.NoteShown("s2", NOTE)))
        assertNull(none.after(LectureEvent.NoteShown("s1", NOTE)))
    }

    @Test
    fun `the user chooses an earlier note, and the current one whichever it is by then`() {
        assertEquals(NEWER, reading.after(LectureEvent.NoteChosen(NEWER))?.note)

        val latest = reading.after(LectureEvent.NoteChosen(null))
        assertNull(latest?.note)
        assertEquals(NEWER, latest.after(LectureEvent.NoteShown("s1", NEWER))?.note)
    }

    @Test
    fun `choosing a note leaves the material open beside it as it is`() {
        assertEquals(paged.material, paged.after(LectureEvent.NoteChosen(NEWER))?.material)
        assertEquals(paged.material, paged.copy(note = null).after(LectureEvent.NoteShown("s1", NEWER))?.material)
    }

    @Test
    fun `another material takes the place of the one open, and closing it leaves the note`() {
        val other = OpenMaterial("m2", "과제.pdf")

        val shown = paged.after(LectureEvent.MaterialOpened(other))

        assertEquals(reading.copy(material = other), shown)
        assertEquals(reading, shown.after(LectureEvent.MaterialClosed))
    }

    @Test
    fun `a page turned is kept for the material it is of only`() {
        assertEquals(Place.Page(9), paged.after(LectureEvent.Turned("m1", 9))?.material?.place)
        assertEquals(paged, paged.after(LectureEvent.Turned("m2", 9)))
        assertEquals(reading, reading.after(LectureEvent.Turned("m1", 9)))
    }

    @Test
    fun `a slide waits for its deck to be counted, and a page turned since is not undone by the count`() {
        val slide = reading.copy(material = OpenMaterial("m1", "슬라이드.pptx", Place.Slide(DECK, 7)))

        val counted = slide.after(LectureEvent.Counted(DECK, Slides(12)))

        assertEquals(Place.Slide(DECK, 7, Slides(12)), counted?.material?.place)
        assertEquals(slide, slide.after(LectureEvent.Counted("ef".repeat(32), Slides(12))))
        assertEquals(paged, paged.after(LectureEvent.Counted(DECK, Slides(12))))
    }

    /** Decision 11: a rendition with pages for hidden slides or notes has no page known to be the slide's. */
    @Test
    fun `a slide is its page only of as many pages as there are slides, and else the first`() {
        fun first(counted: Slides?, pages: Int) = Place.Slide(DECK, 7, counted).first(pages)

        assertEquals(6, first(Slides(12), 12))
        assertEquals(0, first(Slides(12), 13))
        assertEquals(0, first(Slides(12), 11))
        assertEquals(0, first(Slides(null), 12))
        assertEquals(0, first(null, 12))
        assertEquals(0, Place.Slide(DECK, 13, Slides(12)).first(12))
        assertEquals(6, Place.Page(6).first(12))
    }

    private companion object {
        val DECK = "cd".repeat(32)
        val NOTE = NoteVersion("n1", "ab".repeat(32), Instant.parse("2026-03-02T05:00:00Z"))
        val NEWER = NoteVersion("n2", "ac".repeat(32), Instant.parse("2026-03-03T05:00:00Z"))
    }
}
