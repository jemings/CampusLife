package campuslife.wire

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Where evidence opens (#16 decision 12): pdf_page and annotation the cited Blob at its page, slide its rendition's page only when the
 * rendition has as many pages as the deck has slides, media_time the segment of the recording as the Hub places it,
 * image_region the photo, the rest the document.
 */
class JumpTest {
    private val timeline = Timeline(
        bootId = "b-1",
        anchors = emptyList(),
        events = listOf(
            TimelineEvent(TimelineEventType.START, 0, 0),
            TimelineEvent(TimelineEventType.SEGMENT_CLOSE, 600_000_000_000, 600_000),
            TimelineEvent(TimelineEventType.SEGMENT_OPEN, 600_000_000_000, 600_000),
            TimelineEvent(TimelineEventType.STOP, 1_200_000_000_000, 1_200_000),
        ),
    )

    private val whole = Recording(timeline, mapOf(0L to SEGMENT0, 1L to SEGMENT1))

    private fun jump(locator: Locator, recording: Recording? = null): Jump? = Jump.of(locator) { recording.takeIf { _ -> it == CAPTURE } }

    private fun onCapture(startMs: Long, endMs: Long = startMs) = Locator.MediaTime(1, MediaAnchor.Capture(CAPTURE), startMs, endMs)

    @Test
    fun `a pdf_page opens the cited Blob itself at that page counted from zero`() {
        assertEquals(Jump.Page(BLOB, 2), jump(Locator.PdfPage(1, BLOB, 3)))
        assertEquals(Jump.Page(BLOB, 0), jump(Locator.PdfPage(1, BLOB, 1)))
    }

    @Test
    fun `handwriting opens the PDF it is on at its page, an original or a rendition alike`() {
        assertEquals(Jump.Page(BLOB, 1), jump(Locator.Annotation(1, BLOB, page = 2, layer = "l", strokes = SEGMENT0)))
        assertEquals(Jump.Page(BLOB, 0), jump(Locator.Annotation(1, BLOB, page = 0, layer = "l", strokes = SEGMENT0)))
    }

    @Test
    fun `a page past an Int or before the first stays a page`() {
        assertEquals(Jump.Page(BLOB, Int.MAX_VALUE), jump(Locator.PdfPage(1, BLOB, Long.MAX_VALUE)))
        assertEquals(Jump.Page(BLOB, Int.MAX_VALUE), jump(Locator.PdfPage(1, BLOB, (1L shl 32) + 1)))
        assertEquals(Jump.Page(BLOB, 0), jump(Locator.PdfPage(1, BLOB, 0)))
        assertEquals(Jump.Page(BLOB, 0), jump(Locator.PdfPage(1, BLOB, Long.MIN_VALUE)))
    }

    @Test
    fun `a slide is the slide of its deck`() {
        assertEquals(Jump.Slide(BLOB, 4), jump(Locator.Slide(1, BLOB, slide = 4, shape = 2)))
    }

    @Test
    fun `a slide opens at its page only when the rendition has as many pages as the deck has slides`() {
        assertEquals(3, Jump.slidePage(slide = 4, slides = 12, pages = 12))
        assertEquals(0, Jump.slidePage(slide = 1, slides = 12, pages = 12))
        assertEquals(11, Jump.slidePage(slide = 12, slides = 12, pages = 12))
        assertNull(Jump.slidePage(slide = 4, slides = 12, pages = 13))
        assertNull(Jump.slidePage(slide = 4, slides = 13, pages = 12))
        assertNull(Jump.slidePage(slide = 4, slides = null, pages = 12))
        assertNull(Jump.slidePage(slide = 13, slides = 12, pages = 12))
        assertNull(Jump.slidePage(slide = 0, slides = 12, pages = 12))
        assertNull("2^32 + 12 slides are not 12 pages", Jump.slidePage(slide = 4, slides = (1L shl 32) + 12, pages = 12))
    }

    @Test
    fun `a media_time on a Capture goes to the segment of its timeline and the place in it`() {
        assertEquals(Jump.Media(SEGMENT1, 100_000), jump(onCapture(700_000, 710_000), whole))
        assertEquals(Jump.Media(SEGMENT0, 1_500), jump(onCapture(1_500), whole))
        assertEquals(Jump.Media(SEGMENT1, 0), jump(onCapture(600_000), whole))
    }

    @Test
    fun `a recording of one segment without a timeline has no place`() {
        assertNull(jump(onCapture(1_500, 2_000), Recording(null, mapOf(0L to SEGMENT0))))
    }

    @Test
    fun `a recording its timeline cannot place opens nothing`() {
        assertNull(jump(onCapture(700_000), Recording(null, mapOf(0L to SEGMENT0, 1L to SEGMENT1))))
        assertNull(jump(onCapture(0)))
    }

    @Test
    fun `a purged segment has no place and the others keep theirs`() {
        val purged = Recording(timeline, mapOf(1L to SEGMENT1))

        assertNull(jump(onCapture(1_500), purged))
        assertEquals(Jump.Media(SEGMENT1, 100_000), jump(onCapture(700_000), purged))
    }

    @Test
    fun `an image_region opens its photo whole`() {
        val box = JsonArray(listOf(0.1, 0.2, 0.5, 0.5).map(::JsonPrimitive))

        assertEquals(Jump.Picture(BLOB), jump(Locator.ImageRegion(1, BLOB, box)))
    }

    @Test
    fun `a media_time on a Blob is that Blob at the cited time`() {
        assertEquals(Jump.Media(SEGMENT1, 42_000), jump(Locator.MediaTime(1, MediaAnchor.Blob(SEGMENT1), 42_000, 43_000)))
        assertEquals(Jump.Media(SEGMENT1, 0), jump(Locator.MediaTime(1, MediaAnchor.Blob(SEGMENT1), -5, 0)))
    }

    @Test
    fun `every other kind opens its document`() {
        val others = listOf(
            Locator.DocPath(1, BLOB, listOf("1장"), 0),
            Locator.SheetRange(1, BLOB, "Sheet1", "A1:B2"),
            Locator.WebSnapshot(1, BLOB, "https://example.invalid/"),
            Locator.LineRange(1, BLOB, 1, 2),
            Locator.ArchiveMember(1, BLOB, listOf("a.txt")),
            Locator.Document(1, BLOB),
            Locator.Unknown("hologram", JsonObject(mapOf("kind" to JsonPrimitive("hologram"), "blob" to JsonPrimitive(BLOB)))),
        )

        for (locator in others) assertEquals("$locator", Jump.Document(BLOB), jump(locator))
        assertNull(jump(Locator.Unknown("somewhere", JsonObject(mapOf("kind" to JsonPrimitive("somewhere"))))))
        assertNull("a number names no Blob", jump(Locator.Unknown("hologram", JsonObject(mapOf("kind" to JsonPrimitive("hologram"), "blob" to JsonPrimitive(5))))))
    }

    private companion object {
        val BLOB = "1".repeat(64)
        val SEGMENT0 = "a".repeat(64)
        val SEGMENT1 = "b".repeat(64)
        const val CAPTURE = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
    }
}
