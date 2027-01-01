package campuslife.android.ui

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.alarm.AlarmSettings
import campuslife.android.campus.Campus
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.UserData
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** "학기·과목" in one pane and in two, and what becomes of what was typed on it (#15 decisions 9, 10 and 19). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h900dp")
class CampusPanesTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val uncaught = ConcurrentLinkedQueue<Throwable>()
    private val busy = Held()
    private lateinit var store: ModelStore
    private lateinit var model: CampusModel
    private lateinit var back: OnBackPressedDispatcher

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        for (row in listOf(HubRows.term(1, TERM), HubRows.course(2, FIRST), HubRows.course(3, SECOND))) store.db.cache().put(row)
        model = model(store.scope(context = handler()))
    }

    @After
    fun close() = store.close()

    @Test
    fun `two panes show the lists and beside them the editor, and until one is opened say so`() {
        show(TWO_PANES)
        compose.onNodeWithText(text(R.string.campus_none_open)).assertIsDisplayed()

        press(FIRST)

        compose.onNodeWithText(text(R.string.campus_none_open)).assertDoesNotExist()
        title(FIRST).assertIsDisplayed()
        row(SECOND).assertIsDisplayed()
        compose.onNode(isSelected() and hasText(FIRST) and hasClickAction()).assertIsDisplayed()
        assertEquals(FIRST, paneTitle())
        press(text(R.string.campus_add_term))
        assertEquals(text(R.string.campus_add_term), paneTitle())
    }

    @Test
    fun `one pane shows the editor in place of the lists`() {
        show(ONE_PANE)
        press(FIRST)

        title(FIRST).assertIsDisplayed()
        row(SECOND).assertDoesNotExist()
    }

    /** Back in one pane left the app before, with what was typed. */
    @Test
    fun `back closes the editor in one pane, and with none open is the app's`() = backCloses(ONE_PANE)

    @Test
    fun `back closes the editor beside the lists, and with none open is the app's`() = backCloses(TWO_PANES)

    private fun backCloses(layout: AppLayout) {
        show(layout)
        assertFalse(back.hasEnabledCallbacks())
        press(FIRST)
        title(FIRST).performTextReplacement("고친 이름")

        assertTrue(back.hasEnabledCallbacks())
        compose.runOnIdle { back.onBackPressed() }
        compose.waitForIdle()

        compose.onNodeWithText("고친 이름").assertDoesNotExist()
        row(FIRST).assertIsDisplayed()
        assertFalse(back.hasEnabledCallbacks())
        compose.onNodeWithText(text(R.string.campus_edit_kept)).assertExists()
        press(FIRST)
        title("고친 이름").assertIsDisplayed()

        press(text(R.string.campus_cancel))
        compose.onNodeWithText(text(R.string.campus_edit_kept)).assertDoesNotExist()
        press(FIRST)
        title(FIRST).assertIsDisplayed()
    }

    @Test
    fun `what was typed on a course is there again after another, and a new one, were opened over it`() {
        show(TWO_PANES)
        press(FIRST)
        title(FIRST).performTextReplacement("고친 이름")

        press(SECOND)
        title(SECOND).assertIsDisplayed()
        press(text(R.string.campus_add_course))
        compose.onNodeWithText("고친 이름").assertDoesNotExist()

        press(FIRST)
        title("고친 이름").assertIsDisplayed()
    }

    @Test
    fun `a save that ends after another course was opened leaves that one open`() = held { live ->
        show(ONE_PANE, live)
        press(FIRST)
        title(FIRST).performTextReplacement("고친 이름")
        press(text(R.string.campus_save))
        press(text(R.string.campus_cancel))
        press(SECOND)
        title(SECOND).performTextReplacement("쓰던 이름")

        busy.runAll()
        compose.waitForIdle()

        title("쓰던 이름").assertIsDisplayed()
        assertEquals(listOf("고친 이름"), courses().map { it.title } - listOf(FIRST, SECOND))
    }

    @Test
    fun `저장 pressed twice before the store answers makes one course`() = held { live ->
        show(ONE_PANE, live)
        press(text(R.string.campus_add_course))
        title("").performTextReplacement("알고리즘")

        val save = compose.onNodeWithText(text(R.string.campus_save)).performScrollTo()
        save.performClick()
        save.performClick()
        busy.runAll()
        compose.waitForIdle()

        assertEquals(1, courses().count { it.title == "알고리즘" })
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    /** What is typed then would not be in what is stored, and would go with the editor as it closes. */
    @Test
    fun `while a course is stored its editor takes no typing`() = held { live ->
        show(ONE_PANE, live)
        press(FIRST)
        press(text(R.string.campus_save))

        compose.onNode(hasText(text(R.string.campus_title)) and hasText(FIRST)).assertIsNotEnabled()
    }

    @Test
    fun `a save a full disk stops is told on the editor, which keeps what was typed`() {
        show(ONE_PANE)
        press(FIRST)
        title(FIRST).performTextReplacement("고친 이름")
        store.fillDisk()

        press(text(R.string.campus_save))

        waitFor(text(R.string.campus_notice_failed))
        compose.onNodeWithText(text(R.string.campus_notice_failed)).assertIsDisplayed()
        title("고친 이름").assertExists()
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    @Test
    fun `a save that fails after another course was opened is told over the lists, and 열기 brings what was typed back`() = held { live ->
        show(TWO_PANES, live)
        press(FIRST)
        title(FIRST).performTextReplacement("고친 이름")
        store.fillDisk()
        press(text(R.string.campus_save))
        press(SECOND)

        val line = context.getString(R.string.campus_edit_lost, "고친 이름")
        waitFor(line)
        compose.onNodeWithText(line).assertIsDisplayed()
        title(SECOND).assertIsDisplayed()

        compose.onNodeWithContentDescription(context.getString(R.string.told_open_named, "고친 이름")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.campus_notice_failed)).assertIsDisplayed()
        title("고친 이름").performScrollTo().assertIsDisplayed()
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    /** Another opened over it, or its failure dismissed, leaves nothing else that tells of it. */
    @Test
    fun `a course and a new one with something typed say so in the lists`() {
        show(TWO_PANES)
        press(FIRST)
        title(FIRST).performTextReplacement("고친 이름")
        press(SECOND)
        val kept = hasText(text(R.string.campus_edit_kept))
        compose.onNode(kept and hasClickAction() and hasText(FIRST)).performScrollTo().assertIsDisplayed()

        press(text(R.string.campus_add_course))
        title("").performTextReplacement("알고리즘")
        press(SECOND)
        compose.onAllNodes(kept).assertCountEquals(2)

        press(FIRST)
        press(text(R.string.campus_cancel))
        compose.onNode(kept and hasText(FIRST)).assertDoesNotExist()
        compose.onAllNodes(kept).assertCountEquals(1)
    }

    /** The list beside the editor lets the term go while the course is typed. */
    @Test
    fun `a course whose term is deleted here says so, and is stored once another or none is chosen`() {
        show(TWO_PANES)
        press(FIRST)
        chooseTerm(TERM)
        inLists(TERM).performScrollTo().performClick()
        press(text(R.string.trash_throw))
        compose.waitUntil(TIMEOUT) { model.timetable.value.terms.isEmpty() }

        press(FIRST)
        assertTermGone()
    }

    @Test
    fun `a course whose term another device deleted says so, and is stored once another or none is chosen`() {
        show(ONE_PANE)
        press(FIRST)
        chooseTerm(TERM)

        store.db.cache().put(HubRows.term(1, TERM, deleted = true))
        compose.waitUntil(TIMEOUT) { model.timetable.value.terms.isEmpty() }

        assertTermGone()
    }

    @Test
    fun `a course whose term is gone can still be deleted`() {
        show(ONE_PANE)
        press(FIRST)
        chooseTerm(TERM)
        store.db.cache().put(HubRows.term(1, TERM, deleted = true))
        compose.waitUntil(TIMEOUT) { model.timetable.value.terms.isEmpty() }
        compose.waitForIdle()

        compose.onNodeWithText(text(R.string.trash_throw)).performScrollTo().assertIsEnabled().performClick()

        compose.waitUntil(TIMEOUT) { model.forms.value.shown == null }
        assertTrue(courses().none { it.title == FIRST })
    }

    private fun assertTermGone() {
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.campus_term_gone)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.campus_save)).performScrollTo().assertIsNotEnabled()

        chooseTerm(text(R.string.campus_no_term))

        compose.onNodeWithText(text(R.string.campus_term_gone)).assertDoesNotExist()
        press(text(R.string.campus_save))
        compose.waitUntil(TIMEOUT) { model.forms.value.done == CampusModel.Notice.SAVED }
        assertEquals(null, courses().single { it.title == FIRST }.fields.termId)
    }

    private fun chooseTerm(title: String) {
        compose.onNode(hasText(title) and hasClickAction() and hasAnyAncestor(hasTestTag(DETAIL_PANE))).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun inLists(title: String) = compose.onNode(hasText(title) and hasClickAction() and hasAnyAncestor(hasTestTag(LIST_PANE)))

    /** A save then was told as an end before its start. */
    @Test
    fun `a course another device deleted while it is edited says so, and is not saved`() {
        show(ONE_PANE)
        press(FIRST)
        title(FIRST).performTextReplacement("고친 이름")

        store.db.cache().put(HubRows.course(2, FIRST, deleted = true))

        waitFor(text(R.string.campus_gone))
        compose.onNodeWithText(text(R.string.campus_gone)).assertIsDisplayed()
        title("고친 이름").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.campus_save)).performScrollTo().assertIsNotEnabled()
        press(text(R.string.campus_cancel))
        row(SECOND).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.campus_edit_gone, "고친 이름")).assertDoesNotExist()
    }

    @Test
    fun `a course deleted after another was opened over what was typed on it is told over the lists until 닫기`() {
        show(TWO_PANES)
        press(FIRST)
        title(FIRST).performTextReplacement("고친 이름")
        press(SECOND)

        store.db.cache().put(HubRows.course(2, FIRST, deleted = true))

        val line = context.getString(R.string.campus_edit_gone, "고친 이름")
        waitFor(line)
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.told_dismiss_named, "고친 이름")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(line).assertDoesNotExist()
        title(SECOND).assertIsDisplayed()
    }

    @Test
    fun `the minutes before a class being typed stay as the screen is made again`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { CampusScreen(ONE_PANE, model) }
        waitFor(FIRST)
        val minutes = hasSetTextAction() and hasText(text(R.string.alarm_lead_minutes))
        compose.onNode(minutes).performScrollTo().performTextReplacement("45")

        restoration.emulateSavedInstanceStateRestore()

        compose.onNode(minutes and hasText("45")).assertExists()
    }

    @Test
    @Config(qualifiers = "w832dp-h2400dp")
    fun `a row is as high as a finger, and touch areas stay apart in two panes`() {
        show(TWO_PANES)
        press(FIRST)

        val term = compose.onNode(hasText(TERM) and hasClickAction() and hasAnyAncestor(hasTestTag(LIST_PANE)))
        assertTrue(term.fetchSemanticsNode().size.height >= 48)
        compose.assertTouchAreasApart()
    }

    private fun model(scope: CoroutineScope) =
        CampusModel(Campus(UserData(store.db)), AlarmSettings(context.getSharedPreferences("campus-panes", Context.MODE_PRIVATE)), {}, scope)

    private fun courses(): List<Campus.Course> = runBlocking { Campus(UserData(store.db)).observe().first() }.courses

    /** A row of the lists, not the field its title is typed in. */
    private fun row(title: String) = compose.onNode(hasText(title) and hasClickAction() and !hasSetTextAction())

    private fun press(text: String) {
        row(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** The name in the editor open, as it reads now. */
    private fun title(now: String) = compose.onNode(hasSetTextAction() and hasText(text(R.string.campus_title)) and hasText(now))

    private fun paneTitle(): String? =
        compose.onNodeWithTag(DETAIL_PANE).fetchSemanticsNode().config.getOrNull(SemanticsProperties.PaneTitle)

    private fun show(layout: AppLayout, model: CampusModel = this.model) {
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            CampusScreen(layout, model)
        }
        waitFor(FIRST)
    }

    /** Over a model whose writes wait for [busy], in a scope of its own as nothing runs it once the store closes. */
    private fun held(test: (CampusModel) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + busy + handler())
        try {
            test(model(scope))
        } finally {
            scope.cancel()
        }
    }

    private fun handler() = CoroutineExceptionHandler { _, thrown -> uncaught += thrown }

    private fun waitFor(text: String) = compose.waitUntil(TIMEOUT) {
        busy.runAll()
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun text(id: Int): String = context.getString(id)

    private companion object {
        const val TIMEOUT = 10_000L
        const val TERM = "2026년 1학기"
        const val FIRST = "자료구조"
        const val SECOND = "선형대수"
    }
}
