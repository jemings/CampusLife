package campuslife.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.data.CachedRow
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.EntityName
import campuslife.wire.wireJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * What is open and typed while the cache is read again from the feed's start, as after the Hub is restored (D24): a row
 * not here yet is not one that is gone.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w840dp-h900dp")
class ReadAgainTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `an accept being edited is not told as gone, is not dropped by back, and goes on once its card is here`() = inApp(CARD, OTHER_CARD) { scenario ->
        compose.goTo(Destination.INBOX)
        waitFor(FIRST)
        edit(FIRST)
        field(FIRST).performTextReplacement("고친 제목")

        readAgain()
        waitForNo(SECOND)

        compose.onNodeWithText(text(R.string.inbox_gone)).assertDoesNotExist()
        compose.onNodeWithText("고친 제목", substring = true).assertIsDisplayed()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        page(OTHER_CARD, last = false)
        waitFor(SECOND)
        compose.onNodeWithText(app.getString(R.string.inbox_edit_gone, FIRST)).assertDoesNotExist()

        page(CARD, last = true)
        waitFor(FIRST)
        edit(FIRST)
        field("고친 제목").assertIsDisplayed()
    }

    @Test
    fun `an accept being edited is told as gone once all is read and its card is not there`() = inApp(CARD, OTHER_CARD) {
        compose.goTo(Destination.INBOX)
        waitFor(FIRST)
        edit(FIRST)
        field(FIRST).performTextReplacement("고친 제목")

        readAgain()
        page(OTHER_CARD, last = false)
        waitForNo(FIRST)
        compose.onNodeWithText(text(R.string.inbox_gone)).assertDoesNotExist()

        page(last = true)
        waitFor(text(R.string.inbox_gone))
    }

    @Test
    fun `an Item being made is not told as given up while its capture is not here yet`() = inApp(HubRows.capture(3, "칠판 사진"), OTHER_CARD) {
        compose.goTo(Destination.INBOX)
        waitFor("칠판 사진")
        compose.onNodeWithText(text(R.string.inbox_make_title)).performScrollTo().performTextReplacement("3주차 판서")

        readAgain()
        page(OTHER_CARD, last = false)
        waitForNo("칠판 사진")
        val gone = app.getString(R.string.inbox_capture_gone, "3주차 판서")
        compose.onNodeWithText(gone).assertDoesNotExist()

        page(last = true)
        waitFor(gone)
    }

    @Test
    fun `a course being typed is not told as gone, waits for its row, and is stored once it is here`() = inApp(COURSE, OTHER_COURSE) {
        openCourse()

        readAgain()
        page(OTHER_COURSE, last = false)
        waitForNo("자료구조")

        compose.onNodeWithText(text(R.string.campus_gone)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.campus_awaited)).assertIsDisplayed()
        field("고친 이름").assertExists()
        compose.onNodeWithText(text(R.string.campus_save)).performScrollTo().assertIsNotEnabled()

        page(COURSE, last = true)
        waitUntil { compose.onAllNodesWithText(text(R.string.campus_awaited)).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText(text(R.string.campus_gone)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.campus_save)).performScrollTo().assertIsEnabled()
    }

    @Test
    fun `a course being typed is told as gone once all is read and it is not there`() = inApp(COURSE, OTHER_COURSE) {
        openCourse()

        readAgain()
        page(OTHER_COURSE, last = false)
        waitForNo("자료구조")
        compose.onNodeWithText(text(R.string.campus_gone)).assertDoesNotExist()

        page(last = true)
        waitFor(text(R.string.campus_gone))
    }

    /** A device whose sync has stopped, as one revoked, reads no page any more: what was typed is still there to read or drop. */
    @Test
    fun `an accept left while its card is not here is told above the cards, to be opened or dropped`() = inApp(CARD, OTHER_CARD) { scenario ->
        compose.goTo(Destination.INBOX)
        waitFor(FIRST)
        edit(FIRST)
        field(FIRST).performTextReplacement("고친 제목")
        readAgain()
        waitForNo(SECOND)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

        waitFor(app.getString(R.string.inbox_edit_awaited, FIRST))
        press(R.string.told_open_named, FIRST)
        compose.onNodeWithText("고친 제목", substring = true).assertIsDisplayed()

        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        press(R.string.told_discard_named, FIRST)
        compose.onNodeWithText(app.getString(R.string.inbox_edit_awaited, FIRST)).assertDoesNotExist()
        page(CARD, last = true)
        waitFor(FIRST)
        compose.onNodeWithText(text(R.string.inbox_edit_kept)).assertDoesNotExist()
    }

    @Test
    fun `an editor left with nothing changed is told of nowhere, though its card is gone`() = inApp(CARD, OTHER_CARD) { scenario ->
        compose.goTo(Destination.INBOX)
        waitFor(FIRST)
        edit(FIRST)
        readAgain()
        waitForNo(SECOND)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

        page(OTHER_CARD, last = true)
        waitFor(SECOND)
        // The cards come before the end of the feed is known, and until then no line would say that one is gone.
        waitUntil { app.graph.inbox.shown.value?.awaits(HubRows.id(1)) == false }

        compose.onNodeWithText(app.getString(R.string.inbox_edit_gone, FIRST)).assertDoesNotExist()
    }

    @Test
    fun `an Item being made is told above the cards while its capture is not here, to be dropped`() = inApp(HubRows.capture(3, "칠판 사진"), OTHER_CARD) {
        compose.goTo(Destination.INBOX)
        waitFor("칠판 사진")
        compose.onNodeWithText(text(R.string.inbox_make_title)).performScrollTo().performTextReplacement("3주차 판서")
        readAgain()

        waitFor(app.getString(R.string.inbox_make_awaited, "3주차 판서"))
        press(R.string.told_discard_named, "3주차 판서")

        page(HubRows.capture(3, "칠판 사진"), last = true)
        waitFor("칠판 사진")
        compose.onNodeWithText("3주차 판서").assertDoesNotExist()
    }

    @Test
    fun `a course being typed is not dropped by back while its row is not here yet`() = inApp(COURSE, OTHER_COURSE) { scenario ->
        openCourse()
        readAgain()
        page(OTHER_COURSE, last = false)
        waitForNo("자료구조")

        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor(app.getString(R.string.campus_edit_awaited, "고친 이름"))
        page(COURSE, last = true)
        waitFor("자료구조")
        compose.onNode(hasText("자료구조") and hasClickAction()).performScrollTo().performClick()

        field("고친 이름").assertExists()
    }

    @Test
    fun `a course being typed is dropped from its line while its row is not here yet`() = inApp(COURSE, OTHER_COURSE) { scenario ->
        openCourse()
        readAgain()
        waitForNo("선형대수")
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        val line = app.getString(R.string.campus_edit_awaited, "고친 이름")
        waitFor(line)

        press(R.string.told_discard_named, "고친 이름")

        compose.onNodeWithText(line).assertDoesNotExist()
    }

    /** The button says so, and it is the way out when nothing more is read. */
    @Test
    fun `a course being typed is dropped by 취소 while its row is not here yet`() = inApp(COURSE, OTHER_COURSE) {
        openCourse()
        readAgain()
        waitForNo("선형대수")

        compose.onNodeWithText(text(R.string.campus_cancel)).performScrollTo().performClick()
        page(COURSE, last = true)
        waitFor("자료구조")
        compose.onNode(hasText("자료구조") and hasClickAction()).performScrollTo().performClick()

        field("자료구조").assertExists()
        compose.onNodeWithText("고친 이름").assertDoesNotExist()
    }

    /** The process before was killed between two pages: the course is here and its term is not. */
    @Test
    fun `a course whose term may only not be here yet does not say it is deleted, and is stored`() = inApp(TERM_COURSE) {
        openCourse()

        compose.onNodeWithText(text(R.string.campus_term_gone)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.campus_save)).performScrollTo().assertIsEnabled().performClick()
        waitUntil { "고친 이름" in sentOfCourse() }
    }

    /** As offline since the app started: no pull has ended, and the deletion is this device's. */
    @Test
    fun `a course whose term was deleted here says so before any pull ended`() = inApp(TERM_COURSE, HubRows.term(8, TERM)) {
        compose.goTo(Destination.CAMPUS)
        waitFor(TERM)
        compose.onNode(hasText(TERM) and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.campus_delete)).performScrollTo().performClick()
        waitForNo(TERM)

        compose.onNode(hasText("자료구조") and hasClickAction()).performScrollTo().performClick()

        waitFor(text(R.string.campus_term_gone))
    }

    @Test
    fun `a material open is not told as gone from the Hub until all is read`() = inApp(HubRows.material(4, "1주차.pdf"), HubRows.material(5, "2주차.pdf")) {
        compose.goTo(Destination.CAPTURE)
        waitFor("1주차.pdf")
        compose.onNodeWithContentDescription(app.getString(R.string.materials_open_named, "1주차.pdf")).performScrollTo().performClick()
        waitFor(text(R.string.materials_to_pairing))

        readAgain()
        waitForNo("2주차.pdf")
        compose.onNodeWithText(text(R.string.materials_removed)).assertDoesNotExist()

        page(last = true)
        waitFor(text(R.string.materials_removed))
    }

    @Test
    fun `a card being reviewed is not told as gone, and is asked again once it is here`() = inApp(CARD_1, CARD_2) {
        beginReview()

        readAgain()
        page(CARD_2, last = false)
        waitFor(text(R.string.cards_again))
        compose.onNodeWithText(app.getString(R.string.cards_gone, STACK)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.cards_reveal)).assertDoesNotExist()

        page(CARD_1, last = true)
        waitFor(text(R.string.cards_reveal))
        compose.onNodeWithText(app.getString(R.string.cards_left, 2)).assertExists()
    }

    @Test
    fun `a card being reviewed is told as gone once all is read and it is not there`() = inApp(CARD_1, CARD_2) {
        beginReview()

        readAgain()
        page(CARD_2, last = true)

        waitFor(app.getString(R.string.cards_gone, STACK))
    }

    /** What the Hub sent before is not there for a while, and the reader keeps the note until all is read (#179). */
    @Test
    fun `a lecture being read is not told as gone, nor its note or its file, until all is read`() {
        inApp {
            onStore { LectureRows.put(app) }
            compose.goTo(Destination.LECTURES)
            waitFor(LectureRows.TITLE)
            compose.onNode(hasText(LectureRows.TITLE) and hasClickAction()).performClick()
            waitFor(LectureRows.FIRST)
            waitUntil { app.graph.lectures.detail.value?.files?.isNotEmpty() == true }
            compose.onNodeWithContentDescription(app.getString(R.string.materials_open_named, LectureRows.FILE)).performClick()
            waitFor(text(R.string.materials_to_pairing))
            val open = app.graph.lectures.open.value
            val gone = listOf(app.getString(R.string.lectures_gone, LectureRows.TITLE), text(R.string.lectures_note_gone), text(R.string.lectures_material_gone))

            readAgain()
            waitFor(text(R.string.lectures_again))
            for (each in gone) compose.onNodeWithText(each).assertDoesNotExist()
            compose.onNodeWithText(LectureRows.FIRST).assertIsDisplayed()

            page(last = true)
            for (each in gone) waitFor(each)
            compose.onNodeWithText(LectureRows.FIRST).assertDoesNotExist()
            assertEquals(open, app.graph.lectures.open.value)
        }
    }

    private fun beginReview() {
        compose.goTo(Destination.CARDS)
        waitFor(app.getString(R.string.cards_start, 2))
        compose.onNodeWithText(app.getString(R.string.cards_start, 2)).performClick()
        waitFor(text(R.string.cards_reveal))
    }

    private fun openCourse() {
        compose.goTo(Destination.CAMPUS)
        waitFor("자료구조")
        compose.onNode(hasText("자료구조") and hasClickAction()).performScrollTo().performClick()
        field("자료구조").performTextReplacement("고친 이름")
        compose.waitForIdle()
    }

    /** The last Mutation of the course the Outbox holds. */
    private fun sentOfCourse(): String =
        runBlocking(Dispatchers.IO) { app.graph.db.outbox().lastOf("item", HubRows.id(6))?.body.orEmpty() }

    /** The Hub answered that its epoch changed: the cache is empty, and stays so until the uploads and the pushes are through. */
    private fun readAgain() = onStore { app.graph.store.epochChanged(EPOCH_2) }

    private var since = 0L

    private fun page(vararg rows: CachedRow, last: Boolean) {
        val changes = rows.map { Change(EntityName(it.entity), it.id, it.rev, deleted = false, data = wireJson.parseToJsonElement(it.data).jsonObject) }
        onStore { app.graph.store.applyPage(ChangesPage(HUB, EPOCH_2, changes, nextSince = ++since, hasMore = !last)) }
    }

    private fun onStore(act: () -> Unit) = runBlocking(Dispatchers.IO) { act() }

    private fun inApp(vararg rows: CachedRow, test: (ActivityScenario<MainActivity>) -> Unit) {
        onStore {
            app.graph.store.knowHub(HUB, EPOCH)
            rows.forEach(app.graph.db.cache()::put)
        }
        ActivityScenario.launch(MainActivity::class.java).use(test)
    }

    /** A button named after what it is of. */
    private fun press(named: Int, of: String) {
        compose.onNodeWithContentDescription(app.getString(named, of)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun edit(title: String) {
        compose.onNode(hasText(text(R.string.inbox_edit)) and hasClickAction() and hasAnySibling(hasText(title))).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun field(now: String) = compose.onNode(hasSetTextAction() and hasText(now))

    private fun waitFor(text: String) = waitUntil { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    /** [text] in the lists, as the pane beside them may still show it. */
    private fun waitForNo(text: String) = waitUntil {
        compose.onAllNodes(hasText(text) and !hasSetTextAction()).fetchSemanticsNodes().none { it.boundsInRoot.left < HALF }
    }

    private fun waitUntil(condition: () -> Boolean) {
        compose.waitUntil(TIMEOUT, condition)
        compose.waitForIdle()
    }

    private fun text(id: Int): String = app.getString(id)

    private companion object {
        const val HUB = "00000001-0000-4000-8000-00000000000a"
        const val EPOCH = "00000001-0000-4000-8000-00000000000b"
        const val EPOCH_2 = "00000001-0000-4000-8000-00000000000c"
        const val TIMEOUT = 10_000L
        const val HALF = 420f
        const val FIRST = "학과 초청 강연"
        const val SECOND = "장학금 안내"
        const val STACK = "스택은 무엇인가?"
        val CARD_1 = HubRows.flashcard(8, STACK)
        val CARD_2 = HubRows.flashcard(9, "큐는 무엇인가?")
        val CARD = HubRows.suggestion(1, FIRST)
        val OTHER_CARD = HubRows.suggestion(2, SECOND)
        val COURSE = HubRows.course(6, "자료구조")
        const val TERM = "2026년 1학기"
        val TERM_COURSE = CachedRow(
            "item",
            HubRows.id(6),
            1,
            """{"id":"${HubRows.id(6)}","kind":"course","schema_version":1,"title":"자료구조","fields":{"term_id":"${HubRows.id(8)}"},"rev":1}""",
        )
        val OTHER_COURSE = HubRows.course(7, "선형대수")
    }
}
