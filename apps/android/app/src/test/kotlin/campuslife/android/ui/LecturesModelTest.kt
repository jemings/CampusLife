package campuslife.android.ui

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.FeedRead
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.lectures.Slides
import campuslife.android.play.Player
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.LecturesModel.Text
import campuslife.android.ui.LecturesRig.Companion.block
import campuslife.android.ui.LecturesRig.Companion.body
import campuslife.android.ui.LecturesRig.Companion.slide
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.Locator
import campuslife.wire.Material
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

/** What stays open on "강의" through what the Hub sends, what the phone drops and a process that ends (#179). */
@RunWith(AndroidJUnit4::class)
class LecturesModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val turns = Held()
    private lateinit var store: ModelStore
    private lateinit var rig: LecturesRig
    private lateinit var model: LecturesModel

    @Before
    fun open() {
        store = ModelStore(
            Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
                .allowMainThreadQueries().build(),
        )
        rig = LecturesRig(store.db, folder.root)
        rig.here(NOTE, body(block("a", "연결 리스트")))
        put(HubRows.lecture(1, "3주차"), HubRows.note(41, 1, NOTE), *deck())
        model = followed()
    }

    @After
    fun close() {
        turns.release()
        store.close()
    }

    private fun put(vararg rows: CachedRow) = rows.forEach(store.db.cache()::put)

    private fun gone(row: CachedRow) = store.db.cache().remove(row.entity, row.id)

    /** A model with a screen that shows it. */
    private fun followed(player: Player? = null): LecturesModel {
        val scope = store.scope(Dispatchers.Default)
        return rig.model(scope, player ?: rig.onePlayer(scope)).also { model ->
            scope.shows(model.list)
            scope.shows(model.detail)
        }
    }

    private fun CoroutineScope.shows(flow: Flow<*>) = launch(start = CoroutineStart.UNDISPATCHED) { flow.collect {} }

    /** A deck of the lecture, a rendition of it, and the extraction its slides are counted in. */
    private fun deck() = arrayOf(
        HubRows.captured(10, "2026-03-01T00:00:00.000Z", origin = "import"),
        HubRows.attachment(11, 10, DECK, "file", "슬라이드.pptx", PPTX),
        HubRows.artifact(12, "rendition", "blob:$DECK", RENDITION),
        HubRows.artifact(13, "extraction", "blob:$DECK", EXTRACTION),
        HubRows.relation("capture:${id(10)}", "about", "item:${id(1)}"),
    )

    private fun <T> eventually(flow: Flow<T>, holds: (T) -> Boolean): T = runBlocking { withTimeout(TIMEOUT) { flow.first(holds) } }

    private fun openLecture(of: LecturesModel = model) {
        val list = eventually(of.list) { it?.courses?.isNotEmpty() == true }!!
        of.open(list.courses.flatMap { it.lectures }.single { it.id == id(1) })
        eventually(of.detail) { it?.id == id(1) }
    }

    private fun shownText(of: LecturesModel = model): String =
        eventually(of.note) { it?.step is Text.Shown }.let { (it!!.step as Text.Shown).body.blocks.first().text!! }

    private fun turn(page: Int) = model.turned((model.material.value?.step as Step.Showing).attempt, page)

    private fun detail(holds: (LectureDetail) -> Boolean) = eventually(model.detail) { it != null && holds(it) }!!

    @Test
    fun `the current note is read as its lecture opens, and is then the one read`() {
        openLecture()

        assertEquals("연결 리스트", shownText())
        assertEquals(id(41), eventually(model.open) { it?.note != null }?.note?.id)
    }

    /** What follows the lecture open has no turn between the two presses, so it finds the same lecture open as before. */
    @Test
    fun `a lecture left and opened again at once has its note read again`() {
        val busy = rig.model(store.scope(turns))
        store.scope(Dispatchers.Default).let { screen -> for (flow in listOf(busy.list, busy.detail)) screen.shows(flow) }
        fun turnsUntil(holds: () -> Boolean) {
            val end = System.nanoTime() + TIMEOUT * 1_000_000
            while (!holds() && System.nanoTime() < end) {
                turns.runAll()
                Thread.sleep(10)
            }
            assertTrue(holds())
        }
        turnsUntil { busy.list.value?.courses?.isNotEmpty() == true }
        val lecture = busy.list.value!!.courses.flatMap { it.lectures }.single { it.id == id(1) }
        busy.open(lecture)
        turnsUntil { busy.note.value?.step is Text.Shown }

        busy.leave()
        busy.open(lecture)

        turnsUntil { busy.note.value?.step is Text.Shown }
    }

    @Test
    fun `a note made anew leaves the one being read, until the latest is asked for`() {
        openLecture()
        shownText()
        rig.here(NEWER, body(block("a", "새로 만든 노트")))

        put(HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z"))
        detail { it.current?.id == id(42) }
        assertEquals("연결 리스트", shownText())
        assertEquals(id(41), model.open.value?.note?.id)
        assertFalse(NEWER in rig.asked)

        model.read(null)
        eventually(model.note) { it?.version?.id == id(42) && it.step is Text.Shown }
        assertEquals(id(42), eventually(model.open) { it?.note != null }?.note?.id)

        model.read(detail { it.earlier.isNotEmpty() }.earlier.single())
        eventually(model.note) { it?.version?.id == id(41) && it.step is Text.Shown }
    }

    @Test
    fun `the note read is not fetched again, nor taken from the reader, as its copy goes or the feed is read again`() {
        openLecture()
        shownText()
        folder.root.resolve(NOTE).delete()

        rig.feed.value = FeedRead.AGAIN
        store.db.cache().clear()
        detail { it.read == FeedRead.AGAIN && it.current == null }
        assertEquals("연결 리스트", shownText())
        put(HubRows.lecture(1, "3주차"), HubRows.note(41, 1, NOTE))
        rig.feed.value = FeedRead.WHOLE
        detail { it.read == FeedRead.WHOLE && it.current != null }

        runBlocking { delay(200) }
        assertEquals("연결 리스트", shownText())
        assertEquals(1, rig.asked.count { it == NOTE })
    }

    /** A purge answers a request to delete, so what was read goes too; not before the whole feed says so (D40). */
    @Test
    fun `a note purged at the Hub leaves the screen once the feed was read, and not before`() {
        openLecture()
        shownText()

        rig.feed.value = FeedRead.AGAIN
        gone(HubRows.note(41, 1, NOTE))
        detail { it.read == FeedRead.AGAIN && it.current == null }
        runBlocking { delay(200) }
        assertEquals("연결 리스트", shownText())

        rig.feed.value = FeedRead.WHOLE
        eventually(model.note) { it?.step !is Text.Shown }
        assertEquals(id(1), model.open.value?.session)
        assertEquals("what was read is still known, to say that it went", id(41), model.open.value?.note?.id)
    }

    @Test
    fun `a PDF purged at the Hub is closed once the feed was read, one cited as one of the lecture's`() {
        rig.here(RENDITION, "%PDF-1.7")
        openLecture()
        val file = detail { it.files.isNotEmpty() }.files.single()
        for (open in listOf({ model.view(file) }, { model.cite(Locator.PdfPage(1, RENDITION, 7)) })) {
            open()
            eventually(model.material) { it?.step is Step.Showing }

            rig.feed.value = FeedRead.AGAIN
            gone(HubRows.artifact(12, "rendition", "blob:$DECK", RENDITION))
            runBlocking { delay(200) }
            assertTrue(model.material.value?.step is Step.Showing)

            rig.feed.value = FeedRead.WHOLE
            eventually(model.material) { it != null && it.step !is Step.Showing }
            assertTrue("what was open stays to be told of", model.open.value?.material != null)
            put(*deck())
            detail { it.files.singleOrNull()?.material is Material.Opens }
            model.close()
        }
    }

    /** The same file handed out in two lectures is one Blob with two rows: a purge of one deletes no bytes. */
    @Test
    fun `a PDF whose row went stays open while another row names the same bytes`() {
        rig.here(RENDITION, "%PDF-1.7")
        val same = HubRows.attachment(51, 50, RENDITION, "file", "같은 파일.pdf", "application/pdf")
        put(HubRows.captured(50, "2026-03-01T00:00:00.000Z", origin = "import"), same)
        openLecture()
        model.view(detail { it.files.isNotEmpty() }.files.single())
        eventually(model.material) { it?.step is Step.Showing }

        gone(HubRows.artifact(12, "rendition", "blob:$DECK", RENDITION))
        detail { it.files.single().material !is Material.Opens }
        runBlocking { delay(200) }
        assertTrue(model.material.value?.step is Step.Showing)

        gone(same)
        eventually(model.material) { it?.step == Step.Purged }
    }

    /** As a Hub restored from a backup may hold again what it had purged. */
    @Test
    fun `a note purged and at the Hub again is read again`() {
        openLecture()
        shownText()
        gone(HubRows.note(41, 1, NOTE))
        eventually(model.note) { it?.step == Text.Purged }

        put(HubRows.note(41, 1, NOTE))

        assertEquals("연결 리스트", shownText())
    }

    @Test
    fun `of the notes left after a purge the latest is asked for, though it is an older one`() {
        rig.here(NEWER, body(block("a", "새로 만든 노트")))
        put(HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z"))
        openLecture()
        assertEquals("새로 만든 노트", shownText())
        gone(HubRows.note(42, 1, NEWER))
        eventually(model.note) { it?.step == Text.Purged }
        detail { it.current?.id == id(41) }

        model.read(null)

        assertEquals("연결 리스트", eventually(model.note) { it?.version?.id == id(41) && it.step is Text.Shown }.let { (it!!.step as Text.Shown).body.blocks.first().text })
    }

    @Test
    fun `another Hub closes all that is open, an original on its way to be saved too`() {
        rig.here(DECK, "원본")
        openLecture()
        shownText()
        model.export(Subject.Shelved(detail { it.files.isNotEmpty() }.files.single()))
        eventually(model.material) { it?.step == Step.Choosing }

        rig.moves.value++

        eventually(model.open) { it == null }
        eventually(model.note) { it == null }
        eventually(model.material) { it == null }
    }

    @Test
    fun `the latest asked for twice is still the one read when another is made`() {
        openLecture()
        shownText()
        model.read(null)
        model.read(null)
        rig.here(NEWER, body(block("a", "새로 만든 노트")))

        put(HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z"))
        detail { it.current?.id == id(42) }

        runBlocking { delay(200) }
        assertEquals("연결 리스트", shownText())
        assertEquals(id(41), model.open.value?.note?.id)
    }

    /** As the feed is read again, the newest note here may be an older one than is read. */
    @Test
    fun `the latest asked for while only an older note came again takes nothing from the reader`() {
        rig.here(NEWER, body(block("a", "새로 만든 노트")))
        put(HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z"))
        openLecture()
        assertEquals("새로 만든 노트", shownText())

        rig.feed.value = FeedRead.AGAIN
        gone(HubRows.note(42, 1, NEWER))
        detail { it.read == FeedRead.AGAIN && it.current?.id == id(41) }
        model.read(null)

        runBlocking { delay(200) }
        assertEquals("새로 만든 노트", shownText())
        assertEquals(id(42), model.open.value?.note?.id)
    }

    @Test
    fun `a note that did not come says why, and comes once asked again`() {
        rig.on(NOTE) { flow { emit(Opened.Unavailable(Reason.OFFLINE)) } }
        openLecture()
        eventually(model.note) { it?.step == Text.Unavailable(Reason.OFFLINE) }
        assertNull(model.open.value?.note)

        rig.here(NOTE, body(block("a", "연결 리스트")))
        model.readAgain()

        assertEquals("연결 리스트", shownText())
    }

    /** As a prune takes it between its fetch and its reading. */
    @Test
    fun `a copy gone before it was read is fetched once more, and then told of`() {
        val file = folder.root.resolve("gone")
        val again = CompletableDeferred<Unit>()
        rig.on(NOTE) {
            val second = rig.asked.count { it == NOTE } == 2
            flow {
                if (second) again.await()
                emit(Opened.Ready(file))
            }
        }
        openLecture()

        runBlocking { withTimeout(TIMEOUT) { while (rig.asked.count { it == NOTE } < 2) delay(5) } }
        assertEquals("not told of while it is fetched again", Text.Coming(null), model.note.value?.step)
        again.complete(Unit)

        eventually(model.note) { it?.step == Text.Unavailable(Reason.CLEARED) }
        assertEquals(2, rig.asked.count { it == NOTE })
    }

    @Test
    fun `a body that is none says so, and nothing of it is in the log`() {
        rig.here(NOTE, """{"blocks":[{"id":"a","block_type":"paragraph","refs":[],"text":"상담 내용" "다음 상담"}]}""")
        openLecture()

        eventually(model.note) { it?.step == Text.Unreadable }
        assertFalse(ShadowLog.getLogs().any { "상담" in it.msg.orEmpty() || "상담" in it.throwable?.toString().orEmpty() })
    }

    @Test
    fun `a note that comes after its lecture was left shows nowhere`() {
        val coming = MutableSharedFlow<Opened>(replay = 1)
        rig.on(NOTE) { coming }
        openLecture()
        eventually(model.note) { it?.step is Text.Coming }

        model.back()
        coming.tryEmit(Opened.Ready(folder.root.resolve(NOTE)))

        assertNull(model.open.value)
        assertNull(model.note.value)
    }

    @Test
    fun `a cited slide opens its deck, and waits for the count of its slides`() {
        val counting = MutableSharedFlow<Opened>(replay = 1)
        val extraction = rig.here(EXTRACTION, body(block("a", "1", refs = slide(DECK, 1)), block("b", "12", refs = slide(DECK, 12)), block("c", "x", refs = slide(NEWER, 40))))
        rig.on(EXTRACTION) { counting }
        rig.here(RENDITION, "%PDF-1.7")
        openLecture()
        detail { it.files.isNotEmpty() }

        model.cite(Locator.Slide(1, DECK, 7))

        eventually(model.material) { it?.step is Step.Showing }
        assertEquals(OpenMaterial(id(11), "슬라이드.pptx", Place.Slide(DECK, 7)), model.open.value?.material)
        counting.tryEmit(Opened.Ready(extraction))
        eventually(model.open) { it?.material?.place == Place.Slide(DECK, 7, Slides(12)) }
    }

    /** What is fetched for the pages on screen begins there. */
    @Test
    fun `the open knows the page a citation begins at before any viewer tells`() {
        rig.here(RENDITION, "%PDF-1.7")
        openLecture()
        detail { it.files.isNotEmpty() }

        model.cite(Locator.PdfPage(1, RENDITION, 5))
        assertEquals(4, eventually(model.material) { it?.step is Step.Showing }?.page)

        model.cite(Locator.Slide(1, DECK, 7))
        assertEquals(6, eventually(model.material) { it?.step is Step.Showing && it.page != 4 }?.page)
    }

    @Test
    fun `a deck whose slides cannot be counted opens at its start`() {
        rig.here(RENDITION, "%PDF-1.7")
        openLecture()
        detail { it.files.isNotEmpty() }

        model.cite(Locator.Slide(1, DECK, 7))

        val place = eventually(model.open) { (it?.material?.place as? Place.Slide)?.counted != null }?.material?.place
        assertEquals(0, (place as Place.InPages).first(12))
    }

    @Test
    fun `a cited page opens the Blob it names at the page, and a page turned to is kept`() {
        rig.here(RENDITION, "%PDF-1.7")
        openLecture()

        model.cite(Locator.PdfPage(1, RENDITION, 7))
        eventually(model.material) { it?.step is Step.Showing }
        assertEquals(OpenMaterial("blob:$RENDITION", "슬라이드.pptx", Place.Page(6)), model.open.value?.material)

        turn(8)
        assertEquals(Place.Page(8), model.open.value?.material?.place)
        model.back()
        assertNull(model.open.value?.material)
        assertNull(model.material.value)
        assertEquals(id(1), model.open.value?.session)
    }

    @Test
    fun `a citation of a file that is not the lecture's, or does not open, opens nothing and says so`() {
        openLecture()
        detail { it.files.isNotEmpty() }

        model.cite(Locator.Slide(1, NEWER, 7))
        assertEquals(LecturesModel.Refused.NOT_HERE, model.refused.value)
        model.dismissRefused()
        assertNull(model.refused.value)

        gone(HubRows.artifact(12, "rendition", "blob:$DECK", RENDITION))
        detail { it.files.single().material == Material.NoRendition }
        model.cite(Locator.Document(1, DECK))
        assertEquals(LecturesModel.Refused.NOT_OPENING, model.refused.value)
        assertNull(model.open.value?.material)
    }

    @Test
    fun `what was open comes back in a process after this one, the note that was read and the page`() {
        rig.here(RENDITION, "%PDF-1.7")
        rig.here(NEWER, body(block("a", "새로 만든 노트")))
        openLecture()
        shownText()
        model.view(detail { it.files.isNotEmpty() }.files.single())
        eventually(model.material) { it?.step is Step.Showing }
        turn(5)
        val saved = model.open.value!!.toBundle()
        val unfound = OpenLecture(id(1), "3주차", material = OpenMaterial(id(11), "슬라이드.pptx", Place.Page(0), unfound = 7))
        assertEquals(unfound, lectureOf(unfound.toBundle()))
        val past = OpenLecture(id(1), "3주차", material = OpenMaterial(id(11), "과제.pdf", Place.Page(11), pastEnd = 99))
        assertEquals(past, lectureOf(past.toBundle()))
        put(HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z"))

        val again = followed()
        again.restore(lectureOf(saved))

        assertEquals(model.open.value, again.open.value)
        assertEquals("연결 리스트", shownText(again))
        val shown = eventually(again.material) { it?.step is Step.Showing }
        assertEquals(id(11), shown?.subject?.key)
        assertEquals(Place.Page(5), again.open.value?.material?.place)
    }

    /** What is told of the place is of what is open, not of the press that opened it. */
    @Test
    fun `a slide whose page was not found is still told of in a process after this one`() {
        rig.here(RENDITION, "%PDF-1.7")
        for (key in listOf(id(11), "blob:$RENDITION")) {
            val again = followed()
            again.restore(OpenLecture(id(1), "3주차", material = OpenMaterial(key, "슬라이드.pptx", Place.Page(0), unfound = 7)))

            eventually(again.material) { it?.step is Step.Showing }

            assertEquals(7L, again.open.value?.material?.unfound)
        }
    }

    @Test
    fun `a cited page comes back in a process after this one, and a material gone since is not opened`() {
        rig.here(RENDITION, "%PDF-1.7")
        val cited = OpenLecture(id(1), "3주차", material = OpenMaterial("blob:$RENDITION", "슬라이드.pptx", Place.Page(6)))
        val again = followed()
        again.restore(cited)
        eventually(again.material) { it?.step is Step.Showing }
        assertEquals(Place.Page(6), again.open.value?.material?.place)

        val other = followed()
        other.restore(cited.copy(material = OpenMaterial(id(99), "옛 자료.pdf", Place.Page(6))))
        eventually(other.note) { it?.step is Text.Shown }
        assertNull(other.material.value)
        assertEquals(id(99), other.open.value?.material?.key)
        other.back()
        assertEquals(id(1), other.open.value?.session)
    }

    @Test
    fun `an original is saved where the user chose, and no other lecture or material takes its place meanwhile`() {
        rig.here(DECK, "원본")
        openLecture()
        val file = detail { it.files.isNotEmpty() }.files.single()

        model.export(Subject.Shelved(file))
        eventually(model.material) { it?.step == Step.Choosing }
        model.cite(Locator.PdfPage(1, RENDITION, 7))
        model.leave()
        assertEquals(id(11), model.open.value?.material?.key)
        assertEquals(Step.Choosing, model.material.value?.step)

        model.chosen(id(11), TARGET)
        eventually(model.material) { it?.step == Step.Saved }
        assertEquals(listOf("원본" to TARGET), rig.saved.toList())
    }

    @Test
    fun `a save given up closes its material and leaves the lecture`() {
        rig.here(DECK, "원본")
        openLecture()
        model.export(Subject.Shelved(detail { it.files.isNotEmpty() }.files.single()))
        eventually(model.material) { it?.step == Step.Choosing }

        model.chosen(id(11), null)

        assertNull(model.material.value)
        assertNull(model.open.value?.material)
        assertTrue(model.open.value != null)
    }

    @Test
    fun `a citation refused is told of no more once the sync brought its file`() {
        gone(HubRows.attachment(11, 10, DECK, "file", "슬라이드.pptx", PPTX))
        rig.feed.value = FeedRead.UNKNOWN
        openLecture()
        detail { it.files.isEmpty() && it.read == FeedRead.UNKNOWN }
        model.cite(Locator.Document(1, DECK))
        assertEquals(LecturesModel.Refused.NOT_HERE, model.refused.value)

        rig.here(RENDITION, "%PDF-1.7")
        put(*deck())
        rig.feed.value = FeedRead.WHOLE

        eventually(model.refused) { it == null }
        assertNull(model.open.value?.material)
        model.cite(Locator.Document(1, DECK))
        eventually(model.material) { it?.step is Step.Showing }
    }

    /** Closed while the lecture stays open, which would take what is named. */
    @Test
    fun `a cited page closed as its name was read does not open`() {
        val player = rig.onePlayer(store.scope(Dispatchers.Default))
        model = followed(player)
        openLecture()
        // The name is read meanwhile, and what comes of it waits for this.
        synchronized(player.lock) {
            model.cite(Locator.PdfPage(1, RENDITION, 7))
            Thread.sleep(200)
            model.close()
        }

        runBlocking { delay(200) }
        assertNull(model.open.value?.material)
        assertNull(model.material.value)
    }

    /** The name is read off the main thread, and its answer comes to a screen that went on. */
    @Test
    fun `a cited page closed while its name is read does not open`() {
        openLecture()
        model.cite(Locator.PdfPage(1, RENDITION, 7))
        model.leave()

        runBlocking { delay(200) }
        assertNull(model.open.value)
        assertNull(model.material.value)
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val TARGET: Uri = Uri.parse("content://campuslife.test/documents/saved")
        val NOTE = "a1".repeat(32)
        val NEWER = "a2".repeat(32)
        val DECK = "d1".repeat(32)
        val RENDITION = "d2".repeat(32)
        val EXTRACTION = "d3".repeat(32)
    }
}
