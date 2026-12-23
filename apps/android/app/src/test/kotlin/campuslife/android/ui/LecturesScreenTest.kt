package campuslife.android.ui

import android.content.Context
import android.view.View
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.R
import campuslife.android.data.BlobFiles
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.FeedRead
import campuslife.android.data.OutboxRow
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.lectures.Stop
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.LecturesRig.Companion.block
import campuslife.android.ui.LecturesRig.Companion.body
import campuslife.android.ui.LecturesRig.Companion.page
import campuslife.android.ui.LecturesRig.Companion.slide
import campuslife.android.ui.LecturesRig.Companion.time
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What "강의" shows and says, to the eye and to a screen reader, in one pane and in two (#179). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h1600dp")
class LecturesScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ModelStore
    private lateinit var rig: LecturesRig
    private lateinit var model: LecturesModel
    private lateinit var back: OnBackPressedDispatcher
    private lateinit var view: View
    private var layout by mutableStateOf(ONE_PANE)

    private val unfound = text(R.string.lectures_unfound, 7)
    private val closed = text(R.string.materials_purged)

    /** What the viewer was given, each time it was drawn. */
    private val viewings = mutableListOf<Viewing>()

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        rig = LecturesRig(store.db, folder.root)
        model = rig.model(store.scope(Dispatchers.Default))
    }

    @After
    fun close() = store.close()

    private fun put(vararg rows: CachedRow) = rows.forEach(store.db.cache()::put)

    private fun show(panes: AppLayout, page: LazyListState = LazyListState()) {
        layout = panes
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            view = LocalView.current
            LecturesScreen(layout, model, {}, {}, page = page, viewer = { viewing, modifier ->
                viewings += viewing
                val first = viewing.first(PAGES)
                // As PdfView tells of the page it begins with.
                LaunchedEffect(Unit) { viewing.onPage(first) }
                Column(modifier) { Text("page ${first + 1}") }
            })
        }
        waitUntil { model.list.value != null }
    }

    private fun openLecture(panes: AppLayout) {
        show(panes)
        waitFor(TITLE)
        press(TITLE)
        waitUntil { model.detail.value != null }
    }

    private fun lectureWith(vararg blocks: String, warnings: String = "") {
        rig.here(NOTE, body(*blocks, warnings = warnings))
        put(HubRows.course(5, COURSE), HubRows.lecture(1, TITLE, course = 5), HubRows.note(41, 1, NOTE))
    }

    @Test
    fun `lectures are under their course, and one pressed shows its note, its course and its day`() {
        lectureWith(block("h", "삽입과 삭제", "heading"), block("a", "앞 노드를 알면 삽입은 O(1)이다."))
        show(ONE_PANE)
        waitFor(TITLE)
        compose.onNode(hasText(COURSE) and isHeading).assertIsDisplayed()

        press(TITLE)
        waitFor("앞 노드를 알면 삽입은 O(1)이다.")

        compose.onNode(hasText(TITLE) and isHeading).assertIsDisplayed()
        compose.onNode(hasText("삽입과 삭제") and isHeading).assertIsDisplayed()
        compose.onNodeWithText("2026-03-02 · $COURSE").assertIsDisplayed()
        compose.onNodeWithTag(LECTURES_LIST).assertDoesNotExist()
    }

    /** Contract decision 10: a model's text is text. */
    @Test
    fun `what a model wrote shows as it is, with no Markdown read in it and nothing in it to press`() {
        val written = "**굵게** [링크](https://example.invalid) # 제목"
        lectureWith(block("a", written))
        openLecture(ONE_PANE)

        waitFor(written)
        compose.onNode(hasText(written) and hasClickAction()).assertDoesNotExist()
    }

    @Test
    fun `a question and a quiz are asked, and the answer comes once asked for`() {
        lectureWith(
            block("q", "왜 O(1)인가?", "question"),
            block("z", "스택은?", "quiz", payload = """{"choices":["선입선출","후입선출"],"answer":1,"explanation":"마지막에 넣은 것이 먼저다."}"""),
            block("t", "표의 글", "table"),
        )
        openLecture(ONE_PANE)

        waitFor(text(R.string.lectures_question, "왜 O(1)인가?"))
        for (each in listOf(text(R.string.lectures_question, "스택은?"), "1. 선입선출", "2. 후입선출", "table", "표의 글")) onPage(each)
        val answer = text(R.string.lectures_answer, "2. 후입선출")
        compose.onNodeWithText(answer).assertDoesNotExist()

        press(text(R.string.lectures_answer_show))

        onPage(answer)
        onPage("마지막에 넣은 것이 먼저다.")
    }

    /** Of #236 decisions 5 and 6: the button is where the question is, and what was made can be taken back right after. */
    @Test
    fun `a question is made a card where it is asked, which is then told, and taken back`() {
        questions()
        openLecture(ONE_PANE)
        waitFor(text(R.string.lectures_cards_make_all, 2))
        onPage(text(R.string.lectures_cards_on_hub))
        onPage(text(R.string.lectures_question, "큐는?"))
        compose.onAllNodesWithText(text(R.string.lectures_card_make)).assertCountEquals(2)

        pressNamedOnPage(text(R.string.lectures_card_make_named, "큐는?"))

        waitFor(text(R.string.lectures_card_made_unsent))
        compose.onNodeWithContentDescription(text(R.string.lectures_card_make_named, "큐는?")).assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.lectures_card_make_named, "스택은?")).assertExists()
        waitFor(text(R.string.lectures_cards_make_all, 1))
        val told = hasText(text(R.string.lectures_cards_made, 1))
        compose.onNode(told and hasAnyAncestor(TOLD)).assertIsDisplayed()

        compose.onNodeWithText(text(R.string.agenda_undo)).performClick()

        waitFor(text(R.string.lectures_cards_make_all, 2))
        waitUntil { compose.onAllNodes(told).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText(text(R.string.agenda_undo)).assertDoesNotExist()
    }

    @Test
    fun `all that are left are made at once, and with none left nothing offers to`() {
        questions()
        openLecture(TWO_PANES)
        waitFor(text(R.string.lectures_cards_make_all, 2))

        press(text(R.string.lectures_cards_make_all, 2))

        waitUntil { compose.onAllNodesWithText(text(R.string.lectures_card_made_unsent)).fetchSemanticsNodes().size == 2 }
        compose.onNodeWithText(text(R.string.lectures_cards_made, 2)).assertIsDisplayed()
        compose.onAllNodesWithText("카드로 만들기", substring = true).assertCountEquals(0)
    }

    @Test
    fun `a card the Hub refused says so on its question, told as it comes, and can be made again`() {
        questions()
        openLecture(TWO_PANES)
        waitFor(text(R.string.lectures_cards_make_all, 2))
        pressNamedOnPage(text(R.string.lectures_card_make_named, "스택은?"))
        waitFor(text(R.string.lectures_card_made_unsent))
        val row = store.db.outbox().inState("pending").single()

        store.db.outbox().decided(row.seq, "rejected", """{"mutation_id":"${row.mutationId}","result":"rejected","reason":"schema"}""", 1)

        val why = text(R.string.lectures_card_refused, text(R.string.lectures_card_refused_schema))
        waitFor(why)
        compose.onNode(hasText(why) and hasAnyAncestor(TOLD)).assertExists()
        compose.onNodeWithText(text(R.string.lectures_card_made_unsent)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.lectures_cards_make_all, 2)).assertExists()

        pressNamedOnPage(text(R.string.lectures_card_again_named, "스택은?"))

        waitFor(text(R.string.lectures_card_made_unsent))
        compose.onNodeWithText(why).assertDoesNotExist()
    }

    @Test
    fun `why a card was refused is said as the Hub said it, or that it is not known`() {
        questions()
        refused("a", """{"mutation_id":"${id(801)}","result":"rejected","reason":"not_canonical"}""", 1)
        refused("b", null, 2)
        openLecture(TWO_PANES)

        waitFor(text(R.string.lectures_card_refused, text(R.string.lectures_card_refused_other, "not_canonical")))
        waitFor(text(R.string.lectures_card_refused, text(R.string.lectures_card_refused_unknown)))
    }

    /** #236 decision 7; what is made already is told all the same. */
    @Test
    fun `no card is made while the feed is not whole, of an earlier note, or for a lecture in the trash, and why is said`() {
        questions()
        put(card(60, "a"))
        rig.feed.value = FeedRead.UNKNOWN
        openLecture(TWO_PANES)
        fun none(why: Int) {
            waitFor(text(why))
            waitFor(text(R.string.lectures_card_made))
            compose.onAllNodesWithText("카드로 만들기", substring = true).assertCountEquals(0)
        }
        none(R.string.lectures_cards_not_whole)
        rig.feed.value = FeedRead.AGAIN
        none(R.string.lectures_cards_not_whole)

        rig.feed.value = FeedRead.WHOLE
        waitFor(text(R.string.lectures_cards_make_all, 1))
        put(HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z"))
        none(R.string.lectures_cards_earlier)

        store.db.cache().remove("artifact", id(42))
        waitFor(text(R.string.lectures_cards_make_all, 1))
        put(HubRows.lecture(1, TITLE, course = 5, deleted = true))
        none(R.string.lectures_cards_no_session)
    }

    @Test
    fun `a note with no question says nothing of cards`() {
        lectureWith(block("a", "앞 노드를 알면 삽입은 O(1)이다."))
        openLecture(TWO_PANES)
        waitFor("앞 노드를 알면 삽입은 O(1)이다.")
        waitUntil { model.making.shown.value != null }

        compose.onNodeWithText(text(R.string.lectures_cards_on_hub)).assertDoesNotExist()
    }

    @Test
    fun `cards the store does not take are told of above the note, until that is closed`() {
        questions()
        openLecture(TWO_PANES)
        waitFor(text(R.string.lectures_cards_make_all, 2))
        store.fillDisk()

        press(text(R.string.lectures_cards_make_all, 2))

        waitFor(text(R.string.lectures_cards_not_stored))
        compose.onNodeWithText(text(R.string.agenda_undo)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.lectures_cards_make_all, 2)).assertExists()
        compose.onNodeWithContentDescription(text(R.string.told_dismiss_named, text(R.string.lectures_cards_named))).performClick()
        waitUntil { compose.onAllNodesWithText(text(R.string.lectures_cards_not_stored)).fetchSemanticsNodes().isEmpty() }
    }

    /** It says to press again, which on another lecture would make other cards. */
    @Test
    fun `what the store did not take is told on its own lecture alone`() {
        questions()
        put(HubRows.lecture(2, "4주차", course = 5))
        openLecture(ONE_PANE)
        waitFor(text(R.string.lectures_cards_make_all, 2))
        store.fillDisk()
        press(text(R.string.lectures_cards_make_all, 2))
        waitFor(text(R.string.lectures_cards_not_stored))

        compose.runOnUiThread { back.onBackPressed() }
        waitFor("4주차")
        press("4주차")
        waitFor(text(R.string.lectures_note_none))
        compose.onNodeWithText(text(R.string.lectures_cards_not_stored)).assertDoesNotExist()

        compose.runOnUiThread { back.onBackPressed() }
        waitFor(TITLE)
        press(TITLE)
        waitFor(text(R.string.lectures_cards_not_stored))
    }

    /** The question "스택은?" is the block "a", and "큐는?" the block "b". */
    private fun questions() = lectureWith(block("p", "본문"), block("a", "스택은?", "question"), block("b", "큐는?", "question"))

    /** A card of the block [block] the Hub has. */
    private fun card(at: Int, block: String) = CachedRow("item", id(at), 1, """{"id":"${id(at)}","kind":"flashcard","schema_version":1,"title":"카드","rev":1,"fields":${forked(block)}}""")

    private fun forked(block: String) = """{"forked_from_artifact":"${id(41)}","forked_from_block":"$block"}"""

    /** The Hub refused the card this phone made of the block [block], and answered [result]. */
    private fun refused(block: String, result: String?, at: Int) {
        val body = """{"mutation_id":"${id(800 + at)}","op":"create","entity":"item","id":"${id(810 + at)}","data":{"kind":"flashcard","title":"카드","fields":${forked(block)}}}"""
        store.db.outbox().add(OutboxRow(mutationId = id(800 + at), op = "create", entity = "item", entityId = id(810 + at), body = body, state = "rejected", result = result))
    }

    private fun pressNamedOnPage(description: String) {
        compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(hasContentDescription(description))
        compose.onNodeWithContentDescription(description).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `the Hub's warnings are said in words with their counts, and one not known by its name`() {
        val codes = listOf("inputs_excluded", "inputs_unprocessed", "inputs_truncated", "inputs_cut", "citations_refused", "blocks_refused")
        val counted = codes.mapIndexed { at, code -> """{"code":"$code","payload":{"count":${at + 2}}}""" }
        lectureWith(block("a", "본문"), warnings = (counted + """{"code":"moon_phase"}""" + """{"code":"inputs_cut"}""").joinToString(","))
        openLecture(ONE_PANE)
        waitFor("본문")

        val words = listOf(
            R.string.lectures_warn_excluded, R.string.lectures_warn_unprocessed, R.string.lectures_warn_truncated,
            R.string.lectures_warn_cut, R.string.lectures_warn_citations, R.string.lectures_warn_blocks,
        )
        words.forEachIndexed { at, each -> onPage(text(each, at + 2)) }
        onPage(text(R.string.lectures_warn_unknown, "moon_phase"))
        onPage(text(R.string.lectures_warn_unknown, "inputs_cut"))
    }

    @Test
    fun `a cited page opens over the materials beside the note, and in one pane over the page, and Back returns to it`() {
        lectureWith(block("a", "본문", refs = page(PDF, 7)), block("b", "근거 없는 문장"))
        put(*pdf())
        rig.here(PDF, "%PDF-1.7")
        openLecture(TWO_PANES)
        waitFor("본문")
        onPage(text(R.string.lectures_no_refs))

        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 7)).performScrollTo().performClick()
        waitFor("page 7")
        compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
        onPage("본문")

        layout = ONE_PANE
        compose.waitForIdle()
        compose.onNodeWithText("page 7").assertIsDisplayed()
        compose.onNodeWithText("본문").assertDoesNotExist()

        compose.runOnUiThread { back.onBackPressed() }
        waitFor("본문")
        compose.runOnUiThread { back.onBackPressed() }
        waitFor(TITLE)
        compose.onNodeWithTag(LECTURES_LIST).assertIsDisplayed()
        assertNull(model.open.value)
    }

    @Test
    fun `a cited slide shows its page only once the slides are counted and as many as the pages`() {
        lectureWith(block("a", "본문", refs = slide(DECK, 7)))
        put(
            HubRows.captured(10, "2026-03-01T00:00:00.000Z", origin = "import"),
            HubRows.attachment(11, 10, DECK, "file", "슬라이드.pptx", PPTX),
            HubRows.artifact(12, "rendition", "blob:$DECK", PDF),
            HubRows.artifact(13, "extraction", "blob:$DECK", EXTRACTION),
            HubRows.relation("capture:${id(10)}", "about", "item:${id(1)}"),
        )
        rig.here(PDF, "%PDF-1.7")
        rig.here(EXTRACTION, body(block("x", "끝", refs = slide(DECK, 12))))
        openLecture(TWO_PANES)
        waitUntil { model.detail.value?.files?.isNotEmpty() == true }
        waitFor("본문")

        compose.onNodeWithContentDescription(text(R.string.inbox_open_slide_named, 7)).performScrollTo().performClick()

        waitFor("page 7")
        compose.onNodeWithText(unfound).assertDoesNotExist()
    }

    /** A rendition with a page more than the deck has slides, and a deck with no extraction here to count them in. */
    @Test
    fun `a cited slide whose page is not known opens the deck at its start, and says that it was not found`() {
        lectureWith(block("a", "본문", refs = slide(DECK, 7)))
        put(
            HubRows.captured(10, "2026-03-01T00:00:00.000Z", origin = "import"),
            HubRows.attachment(11, 10, DECK, "file", "슬라이드.pptx", PPTX),
            HubRows.artifact(12, "rendition", "blob:$DECK", PDF),
            HubRows.artifact(13, "extraction", "blob:$DECK", EXTRACTION),
            HubRows.relation("capture:${id(10)}", "about", "item:${id(1)}"),
        )
        rig.here(PDF, "%PDF-1.7")
        rig.here(EXTRACTION, body(block("x", "끝", refs = slide(DECK, PAGES - 1))))
        openLecture(TWO_PANES)
        waitUntil { model.detail.value?.files?.isNotEmpty() == true }
        waitFor("본문")
        val cited = compose.onNodeWithContentDescription(text(R.string.inbox_open_slide_named, 7))

        cited.performScrollTo().performClick()
        waitFor("page 1")
        waitFor(unfound)
        compose.runOnUiThread { viewings.last().onPage(3) }
        compose.waitForIdle()
        compose.onNodeWithText(unfound).assertIsDisplayed()

        compose.runOnUiThread { model.close() }
        compose.waitForIdle()
        compose.onNodeWithText(unfound).assertDoesNotExist()
        store.db.cache().remove("artifact", id(13))
        compose.waitForIdle()
        cited.performScrollTo().performClick()
        waitFor(unfound)
    }

    /** #17: the lecture's viewer stands between the open and the one that draws, and passes the handwriting on. */
    @Test
    fun `the handwriting on a lecture's file reaches its viewer, and the switch the open`() {
        lectureWith(block("a", "본문"))
        put(*pdf())
        rig.here(PDF, "%PDF-1.7")
        openLecture(TWO_PANES)
        waitUntil { model.detail.value?.files?.isNotEmpty() == true }
        compose.runOnIdle { model.view(model.detail.value!!.files.single()) }
        waitUntil { viewings.isNotEmpty() }

        compose.runOnIdle { viewings.last().ink.onShow(false) }

        waitUntil { !viewings.last().ink.ink.shown }
        assertEquals(false, model.material.value?.ink?.shown)
    }

    /** What is fetched first is of the page on screen, which the open is to know though the place is the lecture's. */
    @Test
    fun `the open hears of the page the lecture's viewer turns to`() {
        lectureWith(block("a", "본문"))
        put(*pdf())
        rig.here(PDF, "%PDF-1.7")
        openLecture(TWO_PANES)
        waitUntil { model.detail.value?.files?.isNotEmpty() == true }
        compose.runOnIdle { model.view(model.detail.value!!.files.single()) }
        waitUntil { viewings.isNotEmpty() }

        compose.runOnIdle { viewings.last().onPage(6) }

        assertEquals(6, model.material.value?.page)
    }

    /** A viewer still scrolling as another page of its document is cited. */
    @Test
    fun `a viewer on its way out does not move the page of the one after it`() {
        lectureWith(block("a", "본문", refs = page(PDF, 7) + "," + page(PDF, 3)))
        put(*pdf())
        rig.here(PDF, "%PDF-1.7")
        openLecture(TWO_PANES)
        waitFor("본문")
        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 7)).performScrollTo().performClick()
        waitFor("page 7")
        val before = viewings.last()

        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 3)).performScrollTo().performClick()
        waitFor("page 3")
        compose.runOnUiThread { before.onPage(9) }

        assertEquals(Place.Page(2), model.open.value?.material?.place)
    }

    @Test
    fun `a slide of a deck that is not the lecture's says so by the note, until dismissed`() {
        lectureWith(block("a", "본문", refs = slide(DECK, 7)))
        openLecture(ONE_PANE)
        waitFor("본문")

        compose.onNodeWithContentDescription(text(R.string.inbox_open_slide_named, 7)).performScrollTo().performClick()

        waitFor(text(R.string.lectures_cite_gone))
        compose.onNodeWithContentDescription(text(R.string.told_dismiss_named, text(R.string.lectures_cite_named))).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.lectures_cite_gone)).assertDoesNotExist()
        compose.onNodeWithText("본문").assertExists()
    }

    @Test
    fun `recordings and photos are named by when they were taken, and each opens under that name`() {
        lectureWith(block("a", "본문"))
        put(*recorded(), HubRows.attachment(23, 20, PHOTO, "photo", more = ""","captured_at":"2026-03-02T01:10:00.000Z""""))
        rig.here(AUDIO, "소리")
        rig.here(PHOTO, "그림이 아닌 것")
        openLecture(TWO_PANES)
        waitUntil { model.detail.value?.photos?.isNotEmpty() == true }
        val recording = text(R.string.lectures_recording, "2026-03-02 10:00")
        val photo = text(R.string.lectures_photo, "2026-03-02 10:10")

        pressNamed(text(R.string.lectures_listen_named, recording))
        waitFor(text(R.string.player_pause))
        compose.onNode(hasText(recording) and isHeading).assertIsDisplayed()
        press(text(R.string.materials_close))

        pressNamed(text(R.string.materials_open_named, photo))
        waitFor(text(R.string.photo_unreadable))
        compose.onNode(hasText(photo) and isHeading).assertIsDisplayed()
    }

    @Test
    fun `what plays shows where it is on the whole recording, and a line of its transcript goes to its time`() {
        lectureWith(block("a", "본문"))
        put(*recorded(), HubRows.artifact(51, "transcript", "blob:$NEXT", SPOKEN))
        for (blob in listOf(AUDIO, NEXT)) rig.here(blob, "소리")
        rig.here(SPOKEN, body(block("a", "첫 줄", "segment", time(NEXT, 0, 5_000)), block("b", "둘째 줄", "segment", time(NEXT, 5_000, 9_000)), block("c", "시각 없는 줄", "segment")))
        openLecture(ONE_PANE)
        waitUntil { model.detail.value?.recordings?.isNotEmpty() == true }
        compose.runOnIdle { model.cite(Locator.MediaTime(1, MediaAnchor.Capture(id(20)), 62_000, 63_000)) }

        waitFor("첫 줄")
        waitFor(text(R.string.player_at, "00:01:02", "00:02:00"))
        val now = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.transcript_now))
        compose.onNode(hasText("첫 줄") and now).assertIsDisplayed()
        compose.onNodeWithText("00:01:05").assertIsDisplayed()
        compose.onNode(hasText("시각 없는 줄") and hasClickAction()).assertDoesNotExist()

        press("둘째 줄")
        waitFor(text(R.string.player_at, "00:01:05", "00:02:00"))
        compose.onNode(hasText("둘째 줄") and now).assertIsDisplayed()
        assertEquals(5_000L, rig.sounds.sounding()?.atMs)

        press(text(R.string.player_pause))
        waitFor(text(R.string.player_play))
        assertNull(rig.sounds.sounding())
        press("첫 줄")
        waitFor(text(R.string.player_pause))
        assertEquals(0L, rig.sounds.sounding()?.atMs)

        // The bar moves the place, and starts nothing.
        press(text(R.string.player_pause))
        waitFor(text(R.string.player_play))
        compose.onNodeWithTag(PLAYER_SLIDER).performSemanticsAction(SemanticsActions.SetProgress) { it(30_000f) }
        waitUntil { model.open.value?.material?.key == "blob:$AUDIO" }
        waitFor(text(R.string.transcript_none))
        waitFor(text(R.string.player_at, "00:00:30", "00:02:00"))
        assertNull(rig.sounds.sounding())
    }

    /** What the user can press is what gets past it. */
    @Test
    fun `past a part that does not play the bar goes on to the next`() {
        lectureWith(block("a", "본문"))
        put(*recorded())
        for (blob in listOf(AUDIO, NEXT)) rig.here(blob, "소리")
        rig.sounds.unplayable += AUDIO
        openLecture(TWO_PANES)
        waitUntil { model.detail.value?.recordings?.isNotEmpty() == true }
        pressNamed(text(R.string.lectures_listen_named, text(R.string.lectures_recording, "2026-03-02 10:00")))
        waitFor(text(R.string.player_unplayable))
        compose.onNodeWithText(text(R.string.materials_save)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.player_play)).assertDoesNotExist()

        compose.onNodeWithTag(PLAYER_SLIDER).performSemanticsAction(SemanticsActions.SetProgress) { it(70_000f) }
        waitFor(text(R.string.player_play))
        compose.onNodeWithText(text(R.string.player_unplayable)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.player_play)).performClick()

        waitUntil { rig.sounds.sounding() != null }
        assertEquals(10_000L, rig.sounds.sounding()?.atMs)
        assertEquals("blob:$NEXT", model.open.value?.material?.key)
    }

    @Test
    fun `from a part that does not play to one that is gone the bar goes back and says why`() {
        lectureWith(block("a", "본문"))
        put(
            HubRows.captured(20, "2026-03-02T01:00:00.000Z", timeline = HubRows.timeline(0, 60_000, 120_000, end = 180_000)),
            HubRows.part(21, 20, AUDIO, 0),
            HubRows.part(23, 20, NEXT, 2),
            HubRows.relation("capture:${id(20)}", "about", "item:${id(1)}"),
        )
        rig.here(AUDIO, "소리")
        rig.sounds.unplayable += AUDIO
        openLecture(TWO_PANES)
        waitUntil { model.detail.value?.recordings?.isNotEmpty() == true }
        pressNamed(text(R.string.lectures_listen_named, text(R.string.lectures_recording, "2026-03-02 10:00")))
        waitFor(text(R.string.player_unplayable))

        compose.onNodeWithTag(PLAYER_SLIDER).performSemanticsAction(SemanticsActions.SetProgress) { it(70_000f) }
        waitFor(text(R.string.player_absent))
        compose.onNodeWithText(text(R.string.player_unplayable)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.player_at, "00:00:00", "00:03:00")).assertIsDisplayed()

        compose.onNodeWithTag(PLAYER_SLIDER).performSemanticsAction(SemanticsActions.SetProgress) { it(5_000f) }
        waitFor(text(R.string.player_at, "00:00:05", "00:03:00"))
        compose.onNodeWithText(text(R.string.player_absent)).assertDoesNotExist()
    }

    /** One whose name the app that shared it did not give. */
    @Test
    fun `an audio file without a name is called that, and the screen is let go dark until it sounds`() {
        lectureWith(block("a", "본문"))
        put(
            HubRows.captured(30, "2026-03-01T00:00:00.000Z", origin = "import"),
            HubRows.attachment(31, 30, AUDIO, "file", null, "audio/mp4"),
            HubRows.relation("attachment:${id(31)}", "about", "item:${id(1)}"),
        )
        rig.on(AUDIO) { flow { emit(Opened.Large(60_000_000)) } }
        openLecture(TWO_PANES)
        val unnamed = text(R.string.materials_unnamed)
        waitFor(unnamed)
        pressNamed(text(R.string.lectures_listen_named, unnamed))
        waitUntil { model.material.value?.step is MaterialsModel.Step.Large }
        compose.onNode(hasText(unnamed) and isHeading).assertIsDisplayed()
        assertFalse(compose.runOnIdle { view.keepScreenOn })

        rig.here(AUDIO, "소리")
        compose.runOnIdle { model.fetchLarge() }
        waitUntil { rig.sounds.sounding() != null }
        compose.onNode(hasText(unnamed) and isHeading).assertIsDisplayed()
        waitUntil { view.keepScreenOn }

        // The bar of a file alone starts nothing either.
        press(text(R.string.player_pause))
        waitFor(text(R.string.player_play))
        compose.onNodeWithTag(PLAYER_SLIDER).performSemanticsAction(SemanticsActions.SetProgress) { it(5_000f) }
        waitFor(text(R.string.player_at, "00:00:05", "00:01:00"))
        compose.onNodeWithText(text(R.string.player_play)).assertIsDisplayed()
        assertNull(rig.sounds.sounding())
    }

    @Test
    fun `why it does not play is said, and while the phone records nothing is to be pressed to play`() {
        lectureWith(block("a", "본문", refs = time(id(20), 1_000, 2_000, capture = true)))
        put(*recorded())
        rig.here(AUDIO, "소리")
        openLecture(ONE_PANE)
        waitUntil { model.detail.value?.recordings?.isNotEmpty() == true }
        val cited = text(R.string.inbox_play_named, "00:00:01")
        waitUntil { compose.onAllNodesWithContentDescription(cited).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(cited).performScrollTo().performClick()
        waitFor(text(R.string.player_pause))
        // A dark screen would stop it.
        waitUntil { view.keepScreenOn }

        compose.runOnIdle { rig.sounds.lost!!(Stop.HEADPHONES) }
        waitFor(text(R.string.player_headphones))
        assertFalse(compose.runOnIdle { view.keepScreenOn })

        rig.recording.value = true
        waitFor(text(R.string.player_recording))
        compose.onNodeWithText(text(R.string.player_play)).assertIsNotEnabled()
        rig.recording.value = false
        waitFor(text(R.string.player_headphones))
        press(text(R.string.player_play))

        waitUntil { rig.sounds.sounding() != null }
        compose.runOnIdle { rig.sounds.sounding()!!.fail() }
        waitFor(text(R.string.player_unplayable))
        compose.onNodeWithText(text(R.string.materials_save)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.player_play)).assertDoesNotExist()
    }

    @Test
    fun `in one pane the materials are after the note, and are gone to at once`() {
        lectureWith(*(1..60).map { block("p$it", "문단 $it") }.toTypedArray())
        put(*pdf())
        openLecture(ONE_PANE)
        waitFor("문단 1")

        press(text(R.string.lectures_to_materials))

        waitFor("과제.pdf")
        compose.onNodeWithText("과제.pdf").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.lectures_files)).assertIsDisplayed()
    }

    @Test
    fun `the place in the note is there again after a material and after a fold`() {
        lectureWith(*(1..60).map { block("p$it", "문단 $it", refs = if (it == 40) page(PDF, 7) else "") }.toTypedArray())
        put(*pdf())
        rig.here(PDF, "%PDF-1.7")
        openLecture(ONE_PANE)
        waitFor("문단 1")
        val cited = hasContentDescription(text(R.string.inbox_open_page_named, 7))
        compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(cited)

        compose.onNode(cited).performClick()
        waitFor("page 7")
        layout = TWO_PANES
        compose.waitForIdle()
        compose.onNodeWithText("문단 40").assertIsDisplayed()
        layout = ONE_PANE
        compose.waitForIdle()
        compose.runOnUiThread { back.onBackPressed() }

        waitFor("문단 40")
        compose.onNodeWithText("문단 40").assertIsDisplayed()
    }

    /** As after the process was gone: the place is there before the text it is in. */
    @Test
    fun `the place in the note waits for a note that is read again`() {
        lectureWith(*(1..60).map { block("p$it", "문단 $it") }.toTypedArray())
        val coming = MutableSharedFlow<Opened>(replay = 1)
        val file = rig.here(NOTE, body(*(1..60).map { block("p$it", "문단 $it") }.toTypedArray()))
        rig.on(NOTE) { coming }
        model.restore(OpenLecture(id(1), TITLE, NoteVersion(id(41), NOTE, Instant.parse("2026-03-02T05:00:00Z"))))
        // "문단 40" comes after the head, the note's own line and 39 others.
        show(ONE_PANE, LazyListState(firstVisibleItemIndex = 41))
        waitFor(text(R.string.lectures_note_reading))

        coming.tryEmit(Opened.Ready(file))

        waitFor("문단 40")
        compose.onNodeWithText("문단 40").assertIsDisplayed()
        compose.onNodeWithText("문단 1").assertDoesNotExist()
    }

    @Test
    fun `a note made anew is offered above the one read, wherever in it that is`() {
        lectureWith(*(1..60).map { block("p$it", "문단 $it") }.toTypedArray())
        openLecture(ONE_PANE)
        waitFor("문단 1")
        compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(hasText("문단 40"))
        rig.here(NEWER, body(block("a", "새로 만든 노트")))

        put(HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z"))
        waitFor(text(R.string.lectures_note_earlier))
        compose.onNodeWithText("문단 40").assertIsDisplayed()

        press(text(R.string.lectures_note_latest))
        waitFor("새로 만든 노트")
        compose.onNodeWithText(text(R.string.lectures_note_earlier)).assertDoesNotExist()
        val earlier = text(R.string.lectures_note_made, "2026-03-02 14:00")
        press(earlier)
        waitFor("문단 1")
        compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(hasText(earlier) and hasClickAction())
        compose.onNode(hasText(earlier) and hasClickAction()).assertIsNotEnabled()
    }

    /** The rows come in pages, and the pass may break off between two notes. */
    @Test
    fun `the latest note is not called an earlier one while only those before it came again`() {
        lectureWith(block("a", "옛 노트"))
        rig.here(NEWER, body(block("a", "새 노트")))
        val newer = HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z")
        put(newer)
        openLecture(ONE_PANE)
        waitFor("새 노트")

        rig.feed.value = FeedRead.AGAIN
        store.db.cache().clear()
        put(HubRows.lecture(1, TITLE), HubRows.note(41, 1, NOTE))
        waitUntil { model.detail.value?.let { it.read == FeedRead.AGAIN && it.current?.id == id(41) } == true }
        compose.onNodeWithText(text(R.string.lectures_note_earlier)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.lectures_note_latest)).assertDoesNotExist()

        put(newer)
        rig.feed.value = FeedRead.WHOLE
        waitUntil { model.detail.value?.let { it.read == FeedRead.WHOLE && it.current?.id == id(42) } == true }
        compose.onNodeWithText(text(R.string.lectures_note_earlier)).assertDoesNotExist()
        onPage("새 노트")
    }

    /** The pass broke off, and the process with it: how much is here is not known, and what is here says nothing of a newer note. */
    @Test
    fun `a note read in the process before is not called an earlier one for an older one alone being here`() {
        lectureWith(block("a", "옛 노트"))
        rig.here(NEWER, body(block("a", "새 노트")))
        rig.feed.value = FeedRead.UNKNOWN
        model.restore(OpenLecture(id(1), TITLE, NoteVersion(id(42), NEWER, Instant.parse("2026-03-03T05:00:00Z"))))
        show(ONE_PANE)

        waitFor("새 노트")
        waitUntil { model.detail.value?.current?.id == id(41) }

        compose.onNodeWithText(text(R.string.lectures_note_earlier)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.lectures_note_latest)).assertDoesNotExist()
    }

    /** "최신 노트로" leads to no older note: what is left after a purge is called that. */
    @Test
    fun `after a purge an older note is offered as the one left`() {
        lectureWith(block("a", "옛 노트"))
        rig.here(NEWER, body(block("a", "새 노트")))
        val newer = HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z")
        put(newer)
        openLecture(ONE_PANE)
        waitFor("새 노트")

        store.db.cache().remove(newer.entity, newer.id)
        waitFor(text(R.string.lectures_note_gone))
        waitFor(text(R.string.lectures_note_left))
        compose.onNodeWithText("새 노트").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.lectures_note_latest)).assertDoesNotExist()

        press(text(R.string.lectures_note_left))
        waitFor("옛 노트")
        compose.onNodeWithText(text(R.string.lectures_note_gone)).assertDoesNotExist()
    }

    @Test
    fun `while the feed is read again nothing is said of a newer note`() {
        lectureWith(block("a", "옛 노트"))
        openLecture(ONE_PANE)
        waitFor("옛 노트")
        put(HubRows.note(42, 1, NEWER, "2026-03-03T05:00:00.000Z"))
        waitFor(text(R.string.lectures_note_earlier))

        rig.feed.value = FeedRead.AGAIN
        waitFor(text(R.string.lectures_again))

        compose.onNodeWithText(text(R.string.lectures_note_earlier)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.lectures_note_latest)).assertDoesNotExist()
        rig.feed.value = FeedRead.WHOLE
        waitFor(text(R.string.lectures_note_earlier))
    }

    @Test
    fun `what the Hub says of a note it did not make is told, with where it is mended`() {
        put(HubRows.lecture(1, TITLE, summary = """{"blocked":1,"blocked_reasons":{"budget_blocked":1,"moon_blocked":1}}"""))
        openLecture(ONE_PANE)

        waitFor(text(R.string.lectures_note_blocked, "${text(R.string.lectures_blocked_budget)}, moon_blocked"))
        onPage(text(R.string.lectures_note_on_hub))

        put(HubRows.lecture(1, TITLE, summary = """{"failed":1}"""))
        waitFor(text(R.string.lectures_note_failed))
        put(HubRows.lecture(1, TITLE, summary = """{"running":1}"""))
        waitFor(text(R.string.lectures_note_making))
        put(HubRows.lecture(1, TITLE))
        waitFor(text(R.string.lectures_note_none))
    }

    /** Nothing is called gone or none before the whole feed was read (D40). */
    @Test
    fun `while the feed is read again, or was not read yet, nothing is said not to be`() {
        lectureWith(block("a", "본문"))
        openLecture(TWO_PANES)
        waitFor("본문")
        val denials = listOf(R.string.lectures_note_none, R.string.lectures_files_none, R.string.lectures_none, R.string.lectures_note_gone)
            .map { text(it) } + text(R.string.lectures_gone, TITLE)

        rig.feed.value = FeedRead.AGAIN
        store.db.cache().clear()
        waitFor(text(R.string.lectures_again))
        waitUntil { model.detail.value?.lecture == null }
        for (each in denials) compose.onNodeWithText(each).assertDoesNotExist()
        onPage("본문")

        rig.feed.value = FeedRead.UNKNOWN
        waitFor(text(R.string.lectures_not_here, TITLE))
        for (each in denials) compose.onNodeWithText(each).assertDoesNotExist()

        rig.feed.value = FeedRead.WHOLE
        waitFor(text(R.string.lectures_gone, TITLE))
        waitFor(text(R.string.lectures_note_gone))
        compose.onNodeWithText("본문").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.lectures_files_none)).assertExists()

        press(text(R.string.lectures_back))
        waitFor(text(R.string.lectures_none))
    }

    @Test
    fun `the list says there are no lectures only once the feed was read`() {
        rig.feed.value = FeedRead.UNKNOWN
        show(ONE_PANE)
        waitFor(text(R.string.lectures_none_here))
        compose.onNodeWithText(text(R.string.lectures_none)).assertDoesNotExist()

        rig.feed.value = FeedRead.AGAIN
        waitFor(text(R.string.lectures_again))
        rig.feed.value = FeedRead.WHOLE
        waitFor(text(R.string.lectures_none))
        // "할 일" makes tasks and events, and no lecture.
        assertFalse("할 일" in text(R.string.lectures_none))
    }

    @Test
    fun `a lecture put in the trash says so, and its note stays to be read`() {
        lectureWith(block("a", "본문"))
        openLecture(ONE_PANE)
        waitFor("본문")

        put(HubRows.lecture(1, TITLE, deleted = true))

        waitFor(text(R.string.lectures_trashed, TITLE))
        onPage("본문")
    }

    /** A copy pruned leaves what is viewed as it is; a purge answers a request to delete, and closes it. */
    @Test
    fun `a material purged while it is viewed is closed and told of, and only once the feed was read`() {
        lectureWith(block("a", "본문"))
        put(*pdf())
        val copy = rig.here(PDF, "%PDF-1.7")
        openLecture(TWO_PANES)
        waitUntil { model.detail.value?.files?.isNotEmpty() == true }
        compose.onNodeWithContentDescription(text(R.string.materials_open_named, "과제.pdf")).performClick()
        waitFor("page 1")

        rig.feed.value = FeedRead.AGAIN
        for (row in pdf()) store.db.cache().remove(row.entity, row.id)
        copy.delete()
        waitUntil { model.detail.value?.files?.isEmpty() == true }
        compose.onNodeWithText(closed).assertDoesNotExist()
        compose.onNodeWithText("page 1").assertIsDisplayed()

        rig.feed.value = FeedRead.WHOLE
        waitFor(closed)
        compose.onNodeWithText("page 1").assertDoesNotExist()
        onPage("본문")
        compose.onNodeWithText(text(R.string.materials_close)).performClick()
        waitFor(text(R.string.lectures_files_none))
    }

    @Test
    fun `a cited page purged while it is viewed is closed and told of`() {
        lectureWith(block("a", "본문", refs = page(PDF, 7)))
        put(*pdf())
        rig.here(PDF, "%PDF-1.7")
        openLecture(TWO_PANES)
        waitFor("본문")
        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 7)).performScrollTo().performClick()
        waitFor("page 7")

        for (row in pdf()) store.db.cache().remove(row.entity, row.id)

        waitFor(closed)
        compose.onNodeWithText("page 7").assertDoesNotExist()
    }

    /** #179 decision 8: what went while the process was gone is said, and the lecture stays. */
    @Test
    fun `a material that is not there when the process begins again is told of, and closing it leaves the lecture`() {
        lectureWith(block("a", "본문"))
        rig.feed.value = FeedRead.UNKNOWN
        model.restore(OpenLecture(id(1), TITLE, material = OpenMaterial(id(31), "과제.pdf", Place.Page(6))))
        show(ONE_PANE)

        waitFor(text(R.string.lectures_material_not_here))
        compose.onNodeWithText("과제.pdf").assertIsDisplayed()
        rig.feed.value = FeedRead.AGAIN
        waitFor(text(R.string.lectures_again))
        rig.feed.value = FeedRead.WHOLE
        waitFor(text(R.string.lectures_material_gone))

        compose.onNodeWithText(text(R.string.materials_close)).performClick()
        waitFor("본문")
    }

    @Test
    fun `a recording that did not go to the Hub yet is told of on the page of its lecture`() {
        lectureWith(block("a", "본문"))
        CaptureOutbox(store.db, BlobFiles(folder.newFolder()), Clock.systemUTC())
            .open(Origin(OriginType.RECORD), listOf(CaptureLink(CaptureLinkType.ABOUT, "item:${id(1)}")))

        openLecture(ONE_PANE)

        waitFor(text(R.string.lectures_unsent))
    }

    @Test
    fun `a Hub that does not answer is told of where the note would be, and the materials are there`() {
        rig.on(NOTE) { flow { emit(Opened.Unavailable(Reason.OFFLINE)) } }
        put(HubRows.lecture(1, TITLE), HubRows.note(41, 1, NOTE), *pdf())
        openLecture(ONE_PANE)

        waitFor(text(R.string.materials_reason_offline))
        waitUntil { model.detail.value?.files?.isNotEmpty() == true }
        onPage("과제.pdf")
        onPage(text(R.string.materials_retry))
        rig.here(NOTE, body(block("a", "본문")))
        press(text(R.string.materials_retry))
        waitFor("본문")
    }

    /** Each pane names itself, so that one that takes the other's place is told. */
    @Test
    fun `the panes are named after what they show`() {
        lectureWith(block("a", "본문", refs = page(PDF, 7)))
        put(*pdf())
        rig.here(PDF, "%PDF-1.7")
        openLecture(TWO_PANES)
        waitFor("본문")
        compose.onNodeWithTag(DETAIL_PANE).assert(titled(TITLE))
        compose.onNodeWithTag(LIST_PANE).assert(titled(text(R.string.lectures_materials)))

        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 7)).performScrollTo().performClick()
        waitFor("page 7")

        compose.onNodeWithTag(LIST_PANE).assert(titled("과제.pdf"))
        compose.onAllNodesWithText("page 7").assertCountEquals(1)
    }

    private fun titled(title: String) = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title)

    /** A recording of two parts of a minute each. */
    private fun recorded() = arrayOf(
        HubRows.captured(20, "2026-03-02T01:00:00.000Z", timeline = HubRows.timeline(0, 60_000, end = 120_000)),
        HubRows.part(21, 20, AUDIO, 0),
        HubRows.part(22, 20, NEXT, 1),
        HubRows.relation("capture:${id(20)}", "about", "item:${id(1)}"),
    )

    private fun pressNamed(description: String) {
        compose.onNodeWithTag(LECTURE_MATERIALS).performScrollToNode(hasContentDescription(description))
        compose.onNodeWithContentDescription(description).performClick()
    }

    /** A PDF of the lecture, "과제.pdf". */
    private fun pdf() = arrayOf(
        HubRows.captured(30, "2026-03-01T00:00:00.000Z", origin = "import"),
        HubRows.attachment(31, 30, PDF, "file", "과제.pdf", "application/pdf"),
        HubRows.relation("attachment:${id(31)}", "about", "item:${id(1)}"),
    )

    /** [text] is on the lecture's page, wherever that is scrolled. */
    private fun onPage(text: String) {
        val here = compose.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag(DETAIL_PANE))).fetchSemanticsNodes()
        if (here.isEmpty()) compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(hasText(text))
    }

    private fun press(text: String) {
        val button = hasText(text) and hasClickAction()
        if (compose.onAllNodes(button).fetchSemanticsNodes().isEmpty()) compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(button)
        compose.onNode(button).performClick()
        compose.waitForIdle()
    }

    private fun waitFor(text: String) = waitUntil { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun waitUntil(holds: () -> Boolean) {
        compose.waitUntil(TIMEOUT, holds)
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private companion object {
        const val TIMEOUT = 10_000L

        /** The pages of any document the viewer shows. */
        const val PAGES = 12
        const val TITLE = "3주차 연결 리스트"
        const val COURSE = "자료구조"
        const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val NOTE = "a1".repeat(32)
        val NEWER = "a2".repeat(32)
        val PDF = "a3".repeat(32)
        val DECK = "d1".repeat(32)
        val EXTRACTION = "d3".repeat(32)
        val AUDIO = "b1".repeat(32)
        val NEXT = "b2".repeat(32)
        val PHOTO = "b3".repeat(32)
        val SPOKEN = "b4".repeat(32)

        /** What a screen reader tells of as it changes. */
        val TOLD = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        val isHeading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
    }
}
