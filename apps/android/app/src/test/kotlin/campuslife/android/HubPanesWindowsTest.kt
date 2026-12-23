package campuslife.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import campuslife.android.MainActivity.Destination
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.INBOX_LIST
import campuslife.android.ui.LIST_PANE
import campuslife.android.ui.assertTouchAreasApart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/** The Inbox, "수집" and "학기·과목" in each window the app may have (#15 decisions 2, 10 and 12), with letters as wide as they are. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HubPanesWindowsTest(private val window: String, private val twoPanes: Boolean) {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `what is opened shows beside its list where there is room for two, and else in its place`() = inApp(window) {
        for (destination in PANED) {
            compose.goTo(destination)
            open(destination)

            compose.onNodeWithTag(DETAIL_PANE).assertIsDisplayed()
            if (twoPanes) compose.onNodeWithTag(LIST_PANE).assertIsDisplayed() else compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
        }
    }

    @Test
    fun `all of each is reached at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        inApp(window) {
            compose.goTo(Destination.INBOX)
            waitForInbox()
            compose.onNodeWithTag(INBOX_LIST).performScrollToNode(hasText(text(R.string.inbox_make)))
            compose.onNodeWithText(text(R.string.inbox_make)).assertIsDisplayed()
            open(Destination.INBOX)
            detail(text(R.string.inbox_accept)).performScrollTo().assertIsDisplayed()
            detail(text(R.string.inbox_cancel)).performScrollTo().assertIsDisplayed()

            compose.goTo(Destination.CAPTURE)
            compose.onNodeWithText(text(R.string.capture_photo)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(text(R.string.capture_import)).performScrollTo().assertIsDisplayed()
            open(Destination.CAPTURE)
            // The fetch ends on a thread of its own, which an idle screen does not wait for.
            waitFor(text(R.string.materials_to_pairing))
            detail(text(R.string.materials_to_pairing)).performScrollTo().assertIsDisplayed()
            detail(text(R.string.materials_close)).performScrollTo().assertIsDisplayed()

            compose.goTo(Destination.CAMPUS)
            waitFor(COURSE)
            compose.onNodeWithText(text(R.string.alarm_lead_apply)).performScrollTo().assertIsDisplayed()
            open(Destination.CAMPUS)
            detail(text(R.string.campus_add_slot)).performScrollTo().assertIsDisplayed()
            detail(text(R.string.campus_save)).performScrollTo().assertIsDisplayed()
            detail(text(R.string.campus_delete)).performScrollTo().assertIsDisplayed()
        }
    }

    /** In a window as wide and tall enough to show it all, as [assertTouchAreasApart] asks. */
    @Test
    fun `touch areas stay apart, in the lists and with something open`() = inApp(window.replace(Regex("h\\d+dp(-land)?"), "h2400dp")) {
        for (destination in PANED) {
            compose.goTo(destination)
            waitFor(titleIn(destination))
            compose.assertTouchAreasApart()
            open(destination)
            compose.assertTouchAreasApart()
        }
    }

    private fun titleIn(destination: Destination): String = when (destination) {
        Destination.INBOX -> SUGGESTION
        Destination.CAPTURE -> MATERIAL
        else -> COURSE
    }

    private fun open(destination: Destination) {
        if (destination == Destination.INBOX) waitForInbox() else waitFor(titleIn(destination))
        when (destination) {
            Destination.INBOX -> {
                compose.onNodeWithTag(INBOX_LIST).performScrollToNode(hasText(text(R.string.inbox_edit)))
                compose.onNodeWithText(text(R.string.inbox_edit)).assertIsDisplayed().performClick()
            }
            Destination.CAPTURE -> {
                // The lists share the pane, or in a low one are under what is above them.
                val lists = hasScrollAction() and hasAnyDescendant(hasText(text(R.string.capture_photo))) and
                    hasAnyDescendant(hasText(MATERIAL)) and !hasTestTag(LIST_PANE)
                compose.onAllNodes(lists).fetchSemanticsNodes().firstOrNull()?.let {
                    compose.onNode(lists).performSemanticsAction(SemanticsActions.ScrollBy) { by -> by(0f, 10_000f) }
                }
                compose.waitForIdle()
                compose.onNodeWithContentDescription(app.getString(R.string.materials_open_named, MATERIAL)).performScrollTo().assertIsDisplayed().performClick()
            }
            else -> compose.onNode(hasText(COURSE) and hasClickAction() and !hasSetTextAction()).performScrollTo().assertIsDisplayed().performClick()
        }
        compose.waitForIdle()
    }

    private fun detail(text: String): SemanticsNodeInteraction = compose.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(hasTestTag(DETAIL_PANE)))

    /** A list too low to hold its cards has them once it is scrolled to them. */
    private fun waitForInbox() {
        compose.waitUntil(TIMEOUT) { app.graph.inbox.shown.value?.cards?.isNotEmpty() == true }
        compose.waitForIdle()
    }

    private fun waitFor(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun text(id: Int): String = app.getString(id)

    private fun inApp(window: String, test: () -> Unit) {
        RuntimeEnvironment.setQualifiers(window)
        val rows = listOf(HubRows.suggestion(1, SUGGESTION), HubRows.capture(2, NOTE), HubRows.material(3, MATERIAL), HubRows.term(4, TERM), HubRows.course(5, COURSE))
        runBlocking(Dispatchers.IO) { for (row in rows) app.graph.db.cache().put(row) }
        ActivityScenario.launch(MainActivity::class.java).use { test() }
    }

    companion object {
        private const val TIMEOUT = 10_000L
        private const val SUGGESTION = "세미나 정리"
        private const val NOTE = "칠판 사진"
        private const val MATERIAL = "1주차 데이터 구조와 알고리즘 강의 자료.pdf"
        private const val TERM = "2026년 1학기"
        private const val COURSE = "데이터 구조와 알고리즘 그리고 그 응용"
        private val PANED = listOf(Destination.INBOX, Destination.CAPTURE, Destination.CAMPUS)

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun windows(): List<Array<Any>> = AppShellWindowsTest.windows()
    }
}
