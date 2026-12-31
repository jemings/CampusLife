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
    fun `a note the user chooses is the one read before its text is here, and one that comes late does not take its place`() {
        val chosen = reading.after(LectureEvent.NoteChosen(NEWER))

        assertEquals(NEWER, chosen?.note)
        assertEquals(chosen, chosen.after(LectureEvent.NoteShown("s1", NOTE)))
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

    @Test
    fun `a page past the end is remembered as the last one shows, until another opens`() {
        val cited = Place.Page(98)
        val opened = reading.copy(material = OpenMaterial("m1", "과제.pdf", cited))

        val past = opened.after(LectureEvent.PagePlaced(cited, 12))
        assertEquals(OpenMaterial("m1", "과제.pdf", Place.Page(11), pastEnd = 99), past?.material)
        assertEquals(99L, past.after(LectureEvent.Turned("m1", 3))?.material?.pastEnd)
        assertNull(past.after(LectureEvent.MaterialOpened(OpenMaterial("m1", "과제.pdf")))?.material?.pastEnd)
        assertEquals("one the document has", opened, opened.after(LectureEvent.PagePlaced(cited, 99)))
        assertEquals("the user went on meanwhile", paged, paged.after(LectureEvent.PagePlaced(cited, 12)))
    }

    @Test
    fun `a slide with no page known to be its is remembered as the document opens at its start, until another opens`() {
        val slide = Place.Slide(DECK, 7, Slides(12))
        val opened = reading.copy(material = OpenMaterial("m1", "슬라이드.pptx", slide))

        assertEquals(OpenMaterial("m1", "슬라이드.pptx", Place.Page(6)), opened.after(LectureEvent.SlidePlaced(slide, 12))?.material)
        val unfound = opened.after(LectureEvent.SlidePlaced(slide, 13))
        assertEquals(OpenMaterial("m1", "슬라이드.pptx", Place.Page(0), unfound = 7), unfound?.material)
        assertEquals(7L, unfound.after(LectureEvent.Turned("m1", 3))?.material?.unfound)
        assertNull(unfound.after(LectureEvent.MaterialOpened(OpenMaterial("m1", "슬라이드.pptx")))?.material?.unfound)
    }

    /** What a viewer tells late is of the place it was given, not of one opened or turned to since. */
    @Test
    fun `a slide placed late moves no other place`() {
        assertEquals(paged, paged.after(LectureEvent.SlidePlaced(Place.Slide(DECK, 7, Slides(12)), 12)))
        assertNull(none.after(LectureEvent.SlidePlaced(Place.Slide(DECK, 7, Slides(12)), 12)))
    }

    @Test
    fun `the pages that ended the drawing of a document stay out as long as it is open, and it is drawn again when asked`() {
        fun after(page: Int?, of: OpenLecture?) = of.after(LectureEvent.DrawingEnded("m1", Drawing.End(page)))
        val first = after(6, paged)
        assertEquals(Drawing(setOf(6), Drawing.End(6)), first?.material?.drawing)

        val again = first.after(LectureEvent.DrawnAgain)
        assertEquals(Drawing(setOf(6)), again?.material?.drawing)
        assertEquals(Drawing(setOf(6, 2), Drawing.End(2)), after(2, again)?.material?.drawing)
        assertEquals("no page is known to have", Drawing(setOf(6), Drawing.End(null)), after(null, again)?.material?.drawing)
        assertEquals(setOf(6), again.after(LectureEvent.Turned("m1", 3))?.material?.drawing?.without)

        assertEquals("another is open", paged, paged.after(LectureEvent.DrawingEnded("m2", Drawing.End(6))))
        assertEquals(Drawing(), again.after(LectureEvent.MaterialOpened(OpenMaterial("m1", "과제.pdf")))?.material?.drawing)
    }

    private companion object {
        val DECK = "cd".repeat(32)
        val NOTE = NoteVersion("n1", "ab".repeat(32), Instant.parse("2026-03-02T05:00:00Z"))
        val NEWER = NoteVersion("n2", "ac".repeat(32), Instant.parse("2026-03-03T05:00:00Z"))
    }
}
