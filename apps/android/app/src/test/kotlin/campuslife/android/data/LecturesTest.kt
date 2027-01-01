package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.lectures.LectureCard
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.LecturePhoto
import campuslife.android.lectures.LectureRecording
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpensAs
import campuslife.android.lectures.Thing
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.Material
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Recording
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The rows a lecture's page is made of, among those that are not its own (#179). */
@RunWith(AndroidJUnit4::class)
class LecturesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val db = memoryDatabase()
    private val feed = MutableStateFlow(FeedRead.WHOLE)
    private val lectures = Lectures(db, UserData(db), feed)

    @After
    fun close() = db.close()

    private fun put(vararg rows: CachedRow) = rows.forEach(db.cache()::put)

    private fun detail(of: Int = SESSION, holds: (LectureDetail) -> Boolean = { true }): LectureDetail =
        runBlocking { withTimeout(10_000) { lectures.observe(id(of)).first(holds) } }

    private fun about(from: String, session: Int = SESSION) = HubRows.relation(from, "about", "item:${id(session)}")

    @Test
    fun `the list is of the lectures alone, without what is in the trash`() {
        put(
            HubRows.course(5, "자료구조"),
            HubRows.lecture(1, "1주차", course = 5),
            HubRows.lecture(2, "2주차", course = 5, date = "2026-03-09"),
            HubRows.lecture(3, "버린 강의", course = 5, deleted = true),
            HubRows.exam(4, "중간고사", course = 5),
        )

        val list = runBlocking { withTimeout(10_000) { lectures.observeList().first() } }

        assertEquals(listOf("자료구조" to listOf("2주차", "1주차")), list.courses.map { course -> course.title to course.lectures.map { it.title } })
        assertEquals(FeedRead.WHOLE, list.read)
    }

    @Test
    fun `a lecture has the photos and recordings about it or about their Capture, in the order taken`() {
        put(
            HubRows.lecture(SESSION, "3주차"),
            HubRows.captured(10, "2026-03-02T01:00:00.000Z"),
            HubRows.part(11, 10, blob(11), 0),
            HubRows.part(12, 10, blob(12), 1),
            about("capture:${id(10)}"),
            HubRows.captured(20, "2026-03-02T00:30:00.000Z"),
            HubRows.part(21, 20, blob(21), 0),
            HubRows.attachment(22, 20, blob(22), "photo", more = ""","captured_at":"2026-03-02T00:40:00.000Z""""),
            HubRows.attachment(23, 20, blob(23), "photo"),
            about("attachment:${id(21)}"),
            about("attachment:${id(22)}"),
            // Of the other session, and of none.
            HubRows.captured(30, "2026-03-02T01:00:00.000Z"),
            HubRows.attachment(31, 30, blob(31), "photo"),
            about("capture:${id(30)}", session = 2),
        )

        val detail = detail()

        assertEquals(
            listOf(
                LectureRecording(id(20), Instant.parse("2026-03-02T00:30:00Z"), Recording(null, mapOf(0L to blob(21)))),
                LectureRecording(id(10), Instant.parse("2026-03-02T01:00:00Z"), Recording(null, mapOf(0L to blob(11), 1L to blob(12)))),
            ),
            detail.recordings,
        )
        assertEquals(listOf(LecturePhoto(id(22), Instant.parse("2026-03-02T00:40:00Z"), blob(22), id(20))), detail.photos)
        assertTrue(detail.files.isEmpty())
    }

    /** Whatever it is, nothing taken in is out of reach: a photo and a recording that no lecture shows are listed with the files. */
    @Test
    fun `the stock is all that was taken in with what each opens as, and lists what no lecture shows`() {
        put(
            HubRows.lecture(SESSION, "3주차"),
            HubRows.lecture(2, "버린 강의", deleted = true),
            HubRows.captured(10, "2026-03-02T01:00:00.000Z"),
            HubRows.part(11, 10, blob(11), 0),
            HubRows.attachment(12, 10, blob(12), "photo"),
            about("attachment:${id(11)}"),
            about("attachment:${id(12)}"),
            HubRows.captured(20, "2026-03-02T02:00:00.000Z"),
            HubRows.part(21, 20, blob(21), 0),
            about("attachment:${id(21)}", session = 2),
            HubRows.captured(30, "2026-03-02T03:00:00.000Z", origin = "camera"),
            HubRows.attachment(31, 30, blob(31), "photo"),
            HubRows.captured(40, "2026-03-02T04:00:00.000Z", origin = "import"),
            HubRows.attachment(41, 40, blob(41), "file", "1.pdf", "application/pdf"),
            HubRows.attachment(42, 40, blob(42), "file", "2.pptx", PPTX),
            HubRows.attachment(43, 40, blob(43), "file", "3.json", "application/json"),
            HubRows.attachment(44, 40, blob(44), "file", "4.wav", "audio/wav"),
            HubRows.attachment(45, 40, blob(45), "file", "5.png", "image/png"),
            HubRows.attachment(46, 40, blob(46), "file", "6.mp4", "video/mp4"),
            HubRows.attachment(47, 40, blob(47), "file", "7.doc"),
            HubRows.captured(50, "2026-03-02T05:00:00.000Z", origin = "share"),
            HubRows.attachment(51, 50, blob(51), "text"),
            HubRows.capture(60, "내일 휴강"),
        )

        val stock = runBlocking { withTimeout(10_000) { lectures.observeStock().first() } }

        val opens = stock.things.associate { it.id to it.opens }
        val files = listOf(OpensAs.PAGES, null, OpensAs.TEXT, OpensAs.SOUND, OpensAs.PICTURE, null, null)
        assertEquals(files, (41..47).map { opens.getValue(id(it)) })
        assertEquals(OpensAs.TEXT to OpensAs.TEXT, opens[id(51)] to stock.of(id(60)).single().opens)
        assertEquals(listOf(51, 41, 42, 43, 44, 45, 46, 47, 31, 20).map(::id), stock.listed.dropLast(1).map { it.id })
        assertEquals(id(60), stock.listed.last().capture)
        assertEquals(setOf(id(10), id(12)), (stock.things - stock.listed.toSet()).map { it.id }.toSet())
        assertEquals("내일 휴강", (stock.of(id(60)).single() as Thing.Words).text)
    }

    /** As a share with a note, and a recording taken up again after the database was lost, which says so in its note. */
    @Test
    fun `the words of a record with files are in the stock beside them, each thing under an id of its own`() {
        put(
            HubRows.lecture(SESSION, "3주차"),
            HubRows.capture(10, "칠판과 함께 온 메모"),
            HubRows.attachment(11, 10, blob(11), "file", "1.pdf", "application/pdf"),
            HubRows.attachment(12, 10, blob(12), "photo"),
            HubRows.capture(20, "되살린 녹음"),
            HubRows.part(21, 20, blob(21), 0),
            about("attachment:${id(21)}"),
            HubRows.capture(30, "글만"),
            HubRows.captured(40, "2026-03-02T04:00:00.000Z", origin = "import"),
            HubRows.attachment(41, 40, blob(41), "file", "2.pdf", "application/pdf"),
        )

        val stock = runBlocking { withTimeout(10_000) { lectures.observeStock().first() } }

        val words = stock.listed.filterIsInstance<Thing.Words>()
        assertEquals(mapOf("칠판과 함께 온 메모" to true, "되살린 녹음" to true, "글만" to false), words.associate { it.text to it.hasFiles })
        assertEquals(listOf(3, 2, 1, 1), listOf(10, 20, 30, 40).map { stock.of(id(it)).size })
        assertEquals(stock.things.size, stock.things.map { it.id }.toSet().size)
        assertEquals("the sound alone is of the lecture", listOf(id(20)), stock.things.filter { stock.lecturesOf(it).isNotEmpty() }.map { it.id })
    }

    /** As the shelf of the iPad ties them: whichever way the Relation is drawn, and from the file, its Capture or its Blob. */
    @Test
    fun `a lecture has the files tied to it by any Relation, with what each opens`() {
        put(
            HubRows.lecture(SESSION, "3주차"),
            HubRows.captured(10, "2026-03-01T00:00:00.000Z", origin = "import"),
            HubRows.attachment(11, 10, blob(11), "file", "슬라이드.pptx", PPTX),
            HubRows.artifact(12, "rendition", "blob:${blob(11)}", blob(12)),
            HubRows.relation("item:${id(SESSION)}", "references", "blob:${blob(11)}"),
            HubRows.captured(20, "2026-03-02T00:00:00.000Z", origin = "import"),
            HubRows.attachment(21, 20, blob(21), "file", "과제.pdf", "application/pdf"),
            about("capture:${id(20)}"),
            HubRows.captured(30, "2026-03-03T00:00:00.000Z", origin = "import"),
            HubRows.attachment(31, 30, blob(31), "file", "남의 자료.pdf", "application/pdf"),
            about("attachment:${id(31)}", session = 2),
        )

        val files = detail().files

        assertEquals(listOf("과제.pdf", "슬라이드.pptx"), files.map { it.attachment.originalFilename })
        assertEquals(blob(12), (files.last().material as Material.Opens).blob)
    }

    @Test
    fun `the note made last is the current one, and those before it are earlier, the latest first`() {
        put(
            HubRows.lecture(SESSION, "3주차"),
            HubRows.note(41, SESSION, blob(41), "2026-03-02T05:00:00.000Z"),
            HubRows.note(42, SESSION, blob(42), "2026-03-04T05:00:00.000Z"),
            HubRows.note(43, SESSION, blob(43), "2026-03-03T05:00:00.000Z"),
            HubRows.note(44, 2, blob(44), "2026-03-05T05:00:00.000Z"),
            HubRows.artifact(45, "transcript", "item:${id(SESSION)}", blob(45), "2026-03-06T05:00:00.000Z"),
        )

        val detail = detail()

        assertEquals(NoteVersion(id(42), blob(42), Instant.parse("2026-03-04T05:00:00Z")), detail.current)
        assertEquals(listOf(id(43), id(41)), detail.earlier.map { it.id })
    }

    @Test
    fun `a lecture has the cards about it as they are called now, and none that is in the trash`() {
        put(HubRows.lecture(SESSION, "트리"), HubRows.flashcard(801, "잎이란?"), HubRows.flashcard(802, "루트란?"), HubRows.flashcard(803, "그래프란?"), HubRows.task(804, "읽기"))
        put(about("item:${id(801)}"), about("item:${id(802)}"), about("item:${id(804)}"))
        assertEquals(listOf("루트란?", "잎이란?"), detail { it.cards.size == 2 }.cards.map { it.front })

        put(HubRows.flashcard(801, "리프란?"), HubRows.flashcard(802, "루트란?", deleted = true))

        assertEquals(listOf(LectureCard(id(801), "리프란?")), detail { it.cards.size == 1 }.cards)
    }

    @Test
    fun `a lecture in the trash and one that is not here are told apart, and keep what they have`() {
        put(HubRows.lecture(SESSION, "3주차", deleted = true), HubRows.note(41, SESSION, blob(41)))

        val trashed = detail()
        assertNull(trashed.lecture)
        assertTrue(trashed.trashed)
        assertEquals(id(41), trashed.current?.id)

        val absent = detail(of = 2)
        assertNull(absent.lecture)
        assertFalse(absent.trashed)
    }

    @Test
    fun `a page says how much of the feed its rows are of, and follows them`() {
        put(HubRows.lecture(SESSION, "3주차", course = 5), HubRows.course(5, "자료구조"))
        assertEquals("자료구조" to FeedRead.WHOLE, detail().let { it.course to it.read })

        feed.value = FeedRead.AGAIN
        assertEquals(FeedRead.AGAIN, detail().read)
        put(HubRows.note(41, SESSION, blob(41)))
        assertEquals(id(41), detail { it.current != null }.current?.id)
    }

    /** Decision 9: only a recording, and only while what it recorded is not in the store. */
    @Test
    fun `a recording of the lecture that is not finished is told, and no other Capture`() {
        put(HubRows.lecture(SESSION, "3주차"))
        val files = BlobFiles(folder.newFolder())
        val captures = Captures(ownerOf(db, files), files, Clock.systemUTC())
        val links = listOf(CaptureLink(CaptureLinkType.ABOUT, "item:${id(SESSION)}"))
        captures.open(Origin(OriginType.CAMERA), links)
        captures.open(Origin(OriginType.RECORD), listOf(CaptureLink(CaptureLinkType.ABOUT, "item:${id(2)}")))
        assertFalse(detail().unfinished)

        val recording = captures.open(Origin(OriginType.RECORD), links, userNote = "3주차")
        assertTrue(detail().unfinished)

        captures.seal(recording)
        assertFalse(detail().unfinished)
    }

    /** #17 decision 14, as "자료" has it. */
    @Test
    fun `a file of the lecture opens the rendition with handwriting, not the newer one without`() {
        put(
            HubRows.lecture(SESSION, "3주차"),
            HubRows.captured(10, "2026-03-02T01:00:00.000Z"),
            HubRows.attachment(11, 10, blob(11), "file", "슬라이드.pptx", PPTX),
            HubRows.artifact(12, "rendition", "blob:${blob(11)}", blob(12), "2026-03-02T05:00:00.000Z"),
            HubRows.artifact(13, "rendition", "blob:${blob(11)}", blob(13), "2026-03-03T05:00:00.000Z"),
            about("attachment:${id(11)}"),
        )
        assertEquals(blob(13), (detail().files.single().material as Material.Opens).blob)

        put(HubRows.layer(14, blob(12), 3, blob(14)))

        assertEquals(blob(12), (detail { (it.files.single().material as Material.Opens).blob != blob(13) }.files.single().material as Material.Opens).blob)
    }

    @Test
    fun `a deck's slides are read from its current extraction`() {
        put(
            HubRows.artifact(51, "extraction", "blob:${blob(11)}", blob(51), "2026-03-02T05:00:00.000Z"),
            HubRows.artifact(52, "extraction", "blob:${blob(11)}", blob(52), "2026-03-03T05:00:00.000Z"),
            HubRows.artifact(53, "extraction", "blob:${blob(12)}", blob(53), "2026-03-04T05:00:00.000Z"),
        )

        assertEquals(blob(52), lectures.extractionOf(blob(11)))
        assertNull(lectures.extractionOf(blob(13)))
    }

    private fun blob(at: Int) = "%02x".format(at).repeat(32)

    private companion object {
        const val SESSION = 1
        const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    }
}
