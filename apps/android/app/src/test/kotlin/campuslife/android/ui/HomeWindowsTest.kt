package campuslife.android.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import campuslife.android.AppShellWindowsTest
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.agenda.AgendaList
import campuslife.android.campus.Campus
import campuslife.android.data.StoreFolder
import campuslife.android.isPlace
import campuslife.android.record.Recordings
import campuslife.android.ui.HomeFixtures.board
import campuslife.android.ui.HomeFixtures.course
import campuslife.android.ui.HomeFixtures.row
import campuslife.android.ui.HomeFixtures.slot
import campuslife.wire.CloudPolicy
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import java.time.Instant
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/** Home in the shell, in each window the app may have (#15 decisions 5, 12 and 18), with letters as wide as they are. */
@OptIn(ExperimentalTestApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeWindowsTest(private val window: String, private val twoPanes: Boolean) {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val agenda = AgendaList(
        mapOf(
            AgendaList.Bucket.TODAY to (1..8).map { row("today $it", ItemKind.TASK, Progress.PLANNED) },
            AgendaList.Bucket.LATER to listOf(row("later", ItemKind.TASK, Progress.PLANNED)),
        ),
    )

    /** Wednesday, with a class at 09:00 to come and one in the afternoon. */
    private val full = HomeShown(
        board(
            "2026-03-04T08:00",
            course(LONG, slot(listOf(1, 3), "09:00", "10:15"), room = "공학관 ".repeat(8)),
            course("선형대수", slot(listOf(3), "13:00", "14:15")),
            agenda = agenda,
        ),
        damaged = listOf(StoreFolder.Damaged(Instant.parse("2026-03-02T01:00:00Z"), read = false)),
        awaiting = 34,
        cardsDue = 56,
    )

    private var activity: ActivityScenario<ComponentActivity>? = null

    @Before
    fun size() = RuntimeEnvironment.setQualifiers(window)

    @After
    fun close() {
        activity?.close()
    }

    @Test
    fun `all that home shows is reached at a font scale of 2, whatever a course is called`() {
        RuntimeEnvironment.setFontScale(2f)
        show(full)

        for (text in listOf(R.string.damaged_kept, R.string.home_class_next, R.string.home_note, R.string.capture_photo, R.string.capture_import)) {
            reach(hasText(app.getString(text)))
        }
        for ((label, count) in listOf(R.string.home_this_week to 3, R.string.home_remaining to 9, R.string.home_awaiting to 34)) {
            reach(hasText(app.getString(label)) and hasText("$count"))
        }
        reach(hasText(app.getString(R.string.home_cards_due, 56)))
        reach(hasText("today 8"))
        if (twoPanes) {
            reach(hasText("선형대수"))
            reach(hasText("later"))
        } else {
            compose.onNodeWithTag(HOME_LIST).assertExists()
            compose.onAllNodes(hasText("later")).assertCountEquals(0)
        }
    }

    /** Decision 18: the button is by the thumb, just above the bar, wherever home is scrolled to. */
    @Test
    fun `start recording is whole in sight, and in one column below the middle and right above the bar`() = startInSight()

    @Test
    fun `start recording is as near at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        startInSight()
    }

    private fun startInSight() {
        show(full)
        if (twoPanes) return reach(hasTestTag(HOME_RECORD))

        for (last in listOf(false, true)) {
            if (last) compose.onNodeWithTag(HOME_LIST).performScrollToNode(hasText("today 8"))
            val button = compose.onNodeWithTag(HOME_RECORD).assertIsDisplayed().fetchSemanticsNode()
            assertEquals(button.size.height, button.boundsInRoot.height.roundToInt())
            val middle = compose.onRoot().fetchSemanticsNode().size.height / 2
            assertTrue("its middle is at ${button.boundsInRoot.center.y}", button.boundsInRoot.center.y > middle)
            val bar = compose.onAllNodes(isPlace).fetchSemanticsNodes().minOf { it.boundsInRoot.top }
            assertTrue("it ends at ${button.boundsInRoot.bottom}, the bar begins at $bar", bar - button.boundsInRoot.bottom in 0f..32f)
        }
    }

    /** In a window as wide and tall enough to show it all, as [assertTouchAreasApart] asks. */
    @Test
    fun `touch areas stay apart`() {
        RuntimeEnvironment.setQualifiers(window.replace(Regex("h\\d+dp(-land)?"), "h2400dp"))
        val bar = if (twoPanes) NavigationSuiteType.WideNavigationRailCollapsed else NavigationSuiteType.ShortNavigationBarMedium
        show(full, AppLayout(bar))

        compose.assertTouchAreasApart()
    }

    /** The start button, what it says of the microphone and the status lines leave the list some of the lowest window. */
    @Test
    fun `all is reached under every status line at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        val recording = Recordings.State.Recording("c", "id of $LONG", paused = false, CloudPolicy.LOCAL_ONLY)
        show(full.copy(microphoneRefused = true)) { statusLines(deviceSecure = false, recording, Campus.Timetable(emptyList(), listOf(course(LONG)))) }

        compose.onNodeWithText(app.getString(R.string.record_recording, LONG)).assertIsDisplayed()
        for (text in listOf(R.string.home_class_next, R.string.home_note, R.string.home_awaiting)) reach(hasText(app.getString(text)))
        reach(hasText("today 8"))
        // Below the list, or in it.
        if (!compose.onNodeWithTag(HOME_RECORD).isDisplayed()) reach(hasTestTag(HOME_RECORD))
    }

    @Test
    fun `the recording is whole in sight over every other status line at a font scale of 2, and a keyboard scrolls to them`() {
        RuntimeEnvironment.setFontScale(2f)
        val recording = Recordings.State.Recording("c", "id of 자료구조", paused = false, CloudPolicy.LOCAL_ONLY)
        show(full) {
            statusLines(deviceSecure = false, recording, Campus.Timetable(emptyList(), listOf(course("자료구조"))))
        }

        val line = compose.onNodeWithText(app.getString(R.string.record_recording, "자료구조")).assertIsDisplayed().fetchSemanticsNode()
        assertEquals(line.size.height, line.boundsInRoot.height.roundToInt())

        val last = compose.onNodeWithText(app.getString(R.string.device_not_secure))
        if (last.isDisplayed()) return
        val lines = compose.onNode(hasScrollAction() and hasAnyDescendant(hasText(app.getString(R.string.device_not_secure))))
        lines.requestFocus()
        repeat(5) { lines.performKeyInput { pressKey(Key.PageDown) } }
        last.assertIsDisplayed()
    }

    @Test
    fun `a recording that begins is in sight though the status lines were scrolled`() {
        RuntimeEnvironment.setFontScale(2f)
        var recording by mutableStateOf<Recordings.State>(Recordings.State.Idle)
        show(full) {
            statusLines(deviceSecure = false, recording, Campus.Timetable(emptyList(), listOf(course("자료구조"))))
        }
        compose.onNodeWithText(app.getString(R.string.device_not_secure)).performScrollTo()

        compose.runOnIdle { recording = Recordings.State.Recording("c", "id of 자료구조", paused = false, CloudPolicy.LOCAL_ONLY) }

        assertWhole(app.getString(R.string.record_recording, "자료구조"))
    }

    @Test
    fun `a status line that begins at the top is whole in sight though the lines were scrolled`() {
        var recording by mutableStateOf(false)
        show(full) { if (recording) listOf(line("녹음 줄")) + LINES else LINES }
        compose.onNodeWithText("줄 29").performScrollTo()

        compose.runOnIdle { recording = true }

        assertWhole("녹음 줄")
    }

    /** What is read further down stays while the first line says something else, or more of it, and as a line begins below. */
    @Test
    fun `a status line that only changes, one that ends and one that begins further down leave the lines where they were scrolled`() {
        var lines by mutableStateOf(listOf(line("녹음 중")) + LINES)
        show(full) { lines }
        compose.onNodeWithText("줄 29").performScrollTo()

        compose.runOnIdle { lines = listOf(line("일시정지", key = "녹음 중", height = 60)) + LINES }
        compose.onNodeWithText("일시정지").assertIsNotDisplayed()

        compose.runOnIdle { lines = LINES }
        compose.onNodeWithText("줄 0").assertIsNotDisplayed()

        compose.runOnIdle { lines = LINES + line("새 줄") }
        compose.onNodeWithText("줄 0").assertIsNotDisplayed()
    }

    private fun line(text: String, key: String = text, height: Int = 40) = StatusLine(key) { Text(text, Modifier.height(height.dp)) }

    private fun assertWhole(text: String) {
        val line = compose.onNodeWithText(text).fetchSemanticsNode()
        assertEquals(line.size.height, line.boundsInRoot.height.roundToInt())
    }

    @Test
    fun `with nothing at all home says what is missing`() {
        show(HomeShown(board("2026-03-04T08:00")))

        reach(hasText(app.getString(R.string.record_no_course)))
        compose.onNodeWithTag(HOME_RECORD).assertDoesNotExist()
        reach(hasText(app.getString(if (twoPanes) R.string.agenda_empty else R.string.home_nothing_today)))
        if (twoPanes) reach(hasText(app.getString(R.string.home_no_classes)))
    }

    @Test
    fun `two panes have today's classes on the left and the list on the right, one column has no second list`() {
        show(full.copy(damaged = emptyList()))

        compose.onAllNodes(hasScrollToNodeAction()).assertCountEquals(if (twoPanes) 2 else 1)
        if (!twoPanes) return
        reach(hasText("선형대수"))
        reach(hasText("later"))
        val classes = compose.onNode(hasText("선형대수")).fetchSemanticsNode().boundsInRoot
        val later = compose.onNode(hasText("later")).fetchSemanticsNode().boundsInRoot
        assertTrue("$classes and $later", classes.right <= later.left)
    }

    /** Launched once the window is set, as an activity keeps the one it began with. */
    private fun show(shown: HomeShown, layout: AppLayout? = null, status: () -> List<StatusLine> = { emptyList() }) {
        activity = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { Home(shown, layout, status) } }
    }

    @Composable
    private fun Home(shown: HomeShown, given: AppLayout?, status: () -> List<StatusLine>) {
        val layout = given ?: AppLayout.of(currentWindowAdaptiveInfo())
        AppShell(layout, Destination.HOME, onGo = {}, awaiting = 0, status = status()) { HomeContent(it, shown, NOTHING) }
    }

    /**
     * Scrolls the list that has [matcher]'s node to it, and sees it there. A list with no height is passed over: the test
     * library scrolls by that height, and never ends.
     */
    private fun reach(matcher: SemanticsMatcher) {
        val lists = compose.onAllNodes(hasScrollToNodeAction())
        val found = lists.fetchSemanticsNodes().withIndex().filter { it.value.size.height > 0 }.map { it.index }.any { runCatching { lists[it].performScrollToNode(matcher) }.isSuccess }
        assertTrue("no list has ${matcher.description}", found)
        compose.onNode(matcher).performScrollTo().assertIsDisplayed()
    }

    companion object {
        private val LONG = "데이터 구조와 알고리즘 그리고 그 응용에 관한 아주 긴 이름의 전공 필수 과목 ".repeat(5).trim()
        private val LINES = List(30) { StatusLine("$it") { Text("줄 $it", Modifier.height(40.dp)) } }
        private val NOTHING = HomeActions({}, {}, {}, {}, {}, {})

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun windows(): List<Array<Any>> = AppShellWindowsTest.windows()
    }
}
