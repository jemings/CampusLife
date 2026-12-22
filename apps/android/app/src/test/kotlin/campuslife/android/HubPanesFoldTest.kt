package campuslife.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.data.CachedRow
import campuslife.android.ui.LIST_PANE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The Inbox, "수집" and "학기·과목" as the window unfolds to two panes and folds to one, the activity made again each time,
 * and as another destination is shown meanwhile (#15 decisions 8 and 9).
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class HubPanesFoldTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    /** The own category too: which of the two inputs shows is a choice of the user's no value tells of. */
    @Test
    fun `an accept being edited goes on, cursor and own category and all`() = inApp(HubRows.suggestion(1, SUGGESTION).asEvent()) { scenario ->
        compose.goTo(Destination.INBOX)
        waitFor(SUGGESTION)
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        field(SUGGESTION).performTextReplacement("중간 보고서")
        field("중간 보고서").performTextInputSelection(TextRange(3))
        compose.onNodeWithText(text(R.string.category_own)).performScrollTo().performClick()

        scenario.becomes(UNFOLDED)
        compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
        field("중간 보고서").performScrollTo().performTextInput("고사 ")
        compose.onNodeWithText(text(R.string.category_own_label)).performScrollTo().performTextReplacement("lab_tour")

        compose.goTo(Destination.HOME)
        compose.goTo(Destination.INBOX)
        scenario.becomes(AppShellTest.FOLDED)

        compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
        field("중간 고사 보고서").performScrollTo().assertIsDisplayed()
        field("lab_tour").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `an Item being made of a capture goes on`() = inApp(HubRows.capture(2, "칠판 사진")) { scenario ->
        compose.goTo(Destination.INBOX)
        waitFor("칠판 사진")
        compose.onNodeWithText(text(R.string.inbox_make_title)).performScrollTo().performTextInput("3주차 판서")

        scenario.becomes(UNFOLDED)
        compose.goTo(Destination.HOME)
        compose.goTo(Destination.INBOX)

        waitFor("칠판 사진")
        field("3주차 판서").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `a course being typed goes on, beside the lists and alone`() = inApp(HubRows.course(5, "자료구조")) { scenario ->
        compose.goTo(Destination.CAMPUS)
        waitFor("자료구조")
        compose.onNode(hasText("자료구조") and hasClickAction()).performScrollTo().performClick()
        field("자료구조").performTextReplacement("자료구조 1")

        scenario.becomes(UNFOLDED)
        compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
        field("자료구조 1").performScrollTo().performTextReplacement("자료구조 12")
        compose.goTo(Destination.HOME)
        compose.goTo(Destination.CAMPUS)

        scenario.becomes(AppShellTest.FOLDED)
        compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
        field("자료구조 12").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `a material open stays open, beside the lists and alone`() = inApp(HubRows.material(3, "1주차.pdf")) { scenario ->
        compose.goTo(Destination.CAPTURE)
        waitFor("1주차.pdf")
        compose.onNodeWithContentDescription(app.getString(R.string.materials_open_named, "1주차.pdf")).performScrollTo().performClick()
        waitFor(text(R.string.materials_to_pairing))

        scenario.becomes(UNFOLDED)
        compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_to_pairing)).assertIsDisplayed()

        scenario.becomes(AppShellTest.FOLDED)
        compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
        compose.onNodeWithText(text(R.string.materials_to_pairing)).assertIsDisplayed()
    }

    private fun field(now: String) = compose.onNode(hasSetTextAction() and hasText(now))

    private fun waitFor(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun text(id: Int): String = app.getString(id)

    private fun CachedRow.asEvent() = copy(data = data.replace(""""kind":"note"""", """"kind":"event"""").replace(""""fields":{}""", """"fields":{"category":"seminar"}"""))

    private fun inApp(row: CachedRow, test: (ActivityScenario<MainActivity>) -> Unit) {
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(row) }
        ActivityScenario.launch(MainActivity::class.java).use(test)
    }

    private fun ActivityScenario<MainActivity>.becomes(window: String) {
        RuntimeEnvironment.setQualifiers(window)
        recreate()
        compose.waitForIdle()
    }

    private companion object {
        const val UNFOLDED = "w750dp-h832dp"
        const val TIMEOUT = 10_000L
        const val SUGGESTION = "학과 초청 강연"
    }
}
