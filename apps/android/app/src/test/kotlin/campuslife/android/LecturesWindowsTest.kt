package campuslife.android

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import campuslife.android.MainActivity.Destination
import campuslife.android.lectures.Playing
import campuslife.android.play.Sounds
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.LECTURES_LIST
import campuslife.android.ui.LECTURE_MATERIALS
import campuslife.android.ui.LECTURE_PAGE
import campuslife.android.ui.LIST_PANE
import campuslife.android.ui.LecturesModel
import campuslife.android.ui.TRANSCRIPT
import campuslife.android.ui.assertNoTextCut
import campuslife.android.ui.assertTouchAreasApart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/** "강의" in each window the app may have (#15 decisions 2, 10 and 12, #179 decision 2), with letters as wide as they are. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LecturesWindowsTest(private val window: String, private val twoPanes: Boolean) {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `the note shows beside what its lecture has where there is room for two, and else in its place`() = inApp(window) {
        openLecture()

        compose.onNodeWithTag(DETAIL_PANE).assertIsDisplayed()
        if (twoPanes) compose.onNodeWithTag(LIST_PANE).assertIsDisplayed() else compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
    }

    @Test
    fun `a material opens in the list's place, and the note stays only beside it`() = inApp(window) {
        openLecture()
        onPage(hasContentDescription(app.getString(R.string.inbox_open_page_named, 7))).performClick()
        waitFor(app.getString(R.string.materials_to_pairing))

        compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
        if (twoPanes) compose.onNodeWithTag(DETAIL_PANE).assertIsDisplayed() else compose.onNodeWithTag(DETAIL_PANE).assertIsNotDisplayed()
    }

    @Test
    fun `all of the list and of a lecture is reached at a font scale of 2, and no text is cut`() {
        RuntimeEnvironment.setFontScale(2f)
        inApp(window) {
            compose.onNodeWithTag(LECTURES_LIST).performScrollToNode(hasText(LectureRows.TITLE))
            compose.assertNoTextCut(LECTURES_LIST)
            openLecture()
            val page = listOf(
                app.getString(R.string.lectures_warn_excluded, 2), LectureRows.FIRST, LectureRows.LONG, app.getString(R.string.lectures_answer_show),
                "문단 ${LectureRows.PARAGRAPHS}", app.getString(R.string.lectures_notes_earlier),
            )
            val has = listOf(LectureRows.FILE, app.getString(R.string.lectures_recording, "2026-03-02 10:00"), app.getString(R.string.lectures_photo, "2026-03-02 10:00"))
            for (text in if (twoPanes) page else page + has) {
                onPage(hasText(text)).assertIsDisplayed()
                compose.assertNoTextCut(LECTURE_PAGE)
            }
        }
    }

    @Test
    fun `what plays and all of its transcript is reached at a font scale of 2, and no text is cut`() {
        RuntimeEnvironment.setFontScale(2f)
        inApp(window) {
            listen()
            val pause = hasText(app.getString(R.string.player_pause))
            // In a low window the player scrolls with the transcript.
            val scrolls = compose.onAllNodes(pause and hasAnyAncestor(hasTestTag(TRANSCRIPT))).fetchSemanticsNodes().isNotEmpty()
            if (scrolls) compose.onNode(pause).performScrollTo()
            compose.onNode(pause).assertIsDisplayed()
            for (text in listOf(LectureRows.SPOKEN, "29. ${LectureRows.LONG}")) {
                compose.onNodeWithTag(TRANSCRIPT).performScrollToNode(hasText(text))
                compose.waitForIdle()
                compose.assertNoTextCut(LIST_PANE)
            }
        }
    }

    @Test
    fun `touch areas stay apart where a recording plays`() = inApp(window.replace(Regex("h\\d+dp(-land)?"), "h6000dp")) {
        listen()
        compose.assertTouchAreasApart()
    }

    /** In a window as wide and tall enough to show it all, as [assertTouchAreasApart] asks. */
    @Test
    fun `touch areas stay apart, in the list and on a lecture`() = inApp(window.replace(Regex("h\\d+dp(-land)?"), "h6000dp")) {
        compose.assertTouchAreasApart()
        openLecture()
        compose.assertTouchAreasApart()
    }

    private fun listen() {
        openLecture()
        // A window made tall may have two panes where the one it was made of has one.
        val beside = compose.onAllNodes(hasTestTag(LECTURE_MATERIALS)).fetchSemanticsNodes().isNotEmpty()
        val list = if (beside) LECTURE_MATERIALS else LECTURE_PAGE
        val row = hasContentDescription(app.getString(R.string.lectures_listen_named, app.getString(R.string.lectures_recording, "2026-03-02 10:00")))
        compose.waitUntil(TIMEOUT) { app.graph.lectures.detail.value?.recordings?.isNotEmpty() == true }
        compose.onNodeWithTag(list).performScrollToNode(row)
        compose.onNode(row).performClick()
        compose.waitUntil(TIMEOUT) { app.graph.lectures.heard.value?.playing == Playing.Sounding && app.graph.lectures.transcriptText.value?.step is LecturesModel.Text.Shown }
        compose.waitForIdle()
    }

    private fun openLecture() {
        compose.onNodeWithTag(LECTURES_LIST).performScrollToNode(hasText(LectureRows.TITLE))
        compose.onNode(hasText(LectureRows.TITLE) and hasClickAction()).performClick()
        compose.waitUntil(TIMEOUT) { app.graph.lectures.open.value?.note != null && app.graph.lectures.detail.value?.files?.isNotEmpty() == true }
        compose.waitForIdle()
    }

    private fun onPage(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(matcher)
        compose.waitForIdle()
        return compose.onNode(matcher and hasAnyAncestor(hasTestTag(LECTURE_PAGE)))
    }

    private fun waitFor(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun inApp(window: String, test: () -> Unit) {
        RuntimeEnvironment.setQualifiers(window)
        val silent = AppGraph(app, openSound = Sounds()::open)
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(silent))
        runBlocking(Dispatchers.IO) { LectureRows.put(app) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.LECTURES)
            waitFor(LectureRows.TITLE)
            test()
        }
    }

    companion object {
        private const val TIMEOUT = 10_000L

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun windows(): List<Array<Any>> = AppShellWindowsTest.windows()
    }
}
