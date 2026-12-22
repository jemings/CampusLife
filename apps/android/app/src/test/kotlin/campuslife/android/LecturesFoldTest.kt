package campuslife.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.LECTURE_PAGE
import campuslife.android.ui.LIST_PANE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A lecture read as the window unfolds and folds, the activity made again each time, and as another destination shows (#179 decision 8). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class LecturesFoldTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `the lecture, its note, the place in it and the material open stay through both folds and another tab`() {
        runBlocking(Dispatchers.IO) { LectureRows.put(app) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.LECTURES)
            waitFor(LectureRows.TITLE)
            compose.onNode(hasText(LectureRows.TITLE) and hasClickAction()).performClick()
            waitFor(LectureRows.FIRST)
            compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(hasText("문단 20"))

            scenario.becomes(UNFOLDED)
            compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
            compose.onNodeWithText("문단 20").assertIsDisplayed()
            compose.onNodeWithTag(LECTURE_PAGE).performScrollToNode(hasContentDescription(cited()))
            compose.onNodeWithContentDescription(cited()).performClick()
            waitFor(app.getString(R.string.materials_to_pairing))
            compose.goTo(Destination.HOME)
            compose.goTo(Destination.LECTURES)
            compose.onNodeWithText(LectureRows.FIRST).assertIsDisplayed()
            val before = app.graph.lectures.open.value

            scenario.becomes(AppShellTest.FOLDED)
            compose.onNodeWithText(app.getString(R.string.materials_to_pairing)).assertIsDisplayed()
            compose.onNodeWithTag(DETAIL_PANE).assertIsNotDisplayed()
            assertEquals(before, app.graph.lectures.open.value)

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(LectureRows.FIRST)
            compose.onNodeWithText(LectureRows.FIRST).assertIsDisplayed()
        }
    }

    private fun cited() = app.getString(R.string.inbox_open_page_named, 7)

    private fun waitFor(text: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun ActivityScenario<MainActivity>.becomes(window: String) {
        RuntimeEnvironment.setQualifiers(window)
        recreate()
        compose.waitForIdle()
    }

    private companion object {
        const val UNFOLDED = "w750dp-h832dp"
        const val TIMEOUT = 10_000L
    }
}
