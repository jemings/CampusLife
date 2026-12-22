package campuslife.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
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
import campuslife.android.ui.CARDS_LIST
import campuslife.android.ui.CARDS_ROUND
import campuslife.android.ui.DETAIL_PANE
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

/** "카드 복습" in each window the app may have (#15 decisions 2, 10 and 12), with letters as wide as they are. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CardsWindowsTest(private val window: String, private val twoPanes: Boolean) {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a card is asked beside the list where there is room for two, and else in its place`() = inApp(window) {
        begin()

        compose.onNodeWithTag(DETAIL_PANE).assertIsDisplayed()
        if (twoPanes) compose.onNodeWithTag(LIST_PANE).assertIsDisplayed() else compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
    }

    @Test
    fun `all of the list and of a card is reached at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        inApp(window) {
            for (text in listOf(app.getString(R.string.cards_exams), EXAM, app.getString(R.string.cards_wrong_times, 1))) {
                compose.onNodeWithTag(CARDS_LIST).performScrollToNode(hasText(text))
                compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag(CARDS_LIST))).assertIsDisplayed()
            }
            compose.onNodeWithTag(CARDS_LIST).performScrollToNode(hasText(start()))
            begin()
            asked(app.getString(R.string.cards_reveal)).performScrollTo().assertIsDisplayed().performClick()
            compose.waitForIdle()
            for (rating in RATINGS) asked(app.getString(rating)).performScrollTo().assertIsDisplayed()
            asked(app.getString(R.string.cards_skip)).performScrollTo().assertIsDisplayed()
        }
    }

    /** In a window as wide and tall enough to show it all, as [assertTouchAreasApart] asks. */
    @Test
    fun `touch areas stay apart, in the list and with a card turned`() = inApp(window.replace(Regex("h\\d+dp(-land)?"), "h2400dp")) {
        compose.assertTouchAreasApart()
        begin()
        asked(app.getString(R.string.cards_reveal)).performClick()
        compose.waitForIdle()
        compose.assertTouchAreasApart()
    }

    private fun start() = app.getString(R.string.cards_start, 2)

    private fun begin() {
        compose.onNode(hasText(start()) and hasClickAction()).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(app.getString(R.string.cards_reveal)).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun asked(text: String) = compose.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(hasTestTag(CARDS_ROUND)))

    private fun inApp(window: String, test: () -> Unit) {
        RuntimeEnvironment.setQualifiers(window)
        val rows = listOf(
            HubRows.course(5, COURSE),
            HubRows.flashcard(1, FRONT, course = 5, explanation = "마지막에 넣은 것이 먼저 나온다.", mcq = """{"choices":["선입선출","후입선출"],"answer":1}"""),
            HubRows.flashcard(2, "큐는 무엇인가?", course = 5),
            HubRows.exam(6, EXAM, course = 5, startsAt = "2099-04-20T01:00:00.000Z"),
            HubRows.recall(7, 2, "again", "2026-03-02T01:00:00.000Z"),
        )
        runBlocking(Dispatchers.IO) { for (row in rows) app.graph.db.cache().put(row) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.CARDS)
            compose.waitUntil(TIMEOUT) { app.graph.cards.deck.value?.let { it.due.size == 2 && it.wrong.size == 1 } == true }
            compose.waitForIdle()
            test()
        }
    }

    companion object {
        private const val TIMEOUT = 10_000L
        private const val COURSE = "데이터 구조와 알고리즘 그리고 그 응용"
        private const val EXAM = "중간고사"
        private const val FRONT = "스택에 넣은 원소가 나오는 차례를 무엇이라 하는가?"
        private val RATINGS = listOf(R.string.cards_again_rating, R.string.cards_hard, R.string.cards_good, R.string.cards_easy)

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun windows(): List<Array<Any>> = AppShellWindowsTest.windows()
    }
}
