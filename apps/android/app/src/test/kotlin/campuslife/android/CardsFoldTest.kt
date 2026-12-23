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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.ui.CARDS_ROUND
import campuslife.android.ui.LIST_PANE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A review as the window unfolds and folds, the activity made again each time, and as another destination shows (#15 decisions 8 and 9). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class CardsFoldTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a card turned stays turned, and what was rated counts once`() {
        runBlocking(Dispatchers.IO) {
            app.graph.db.cache().put(HubRows.flashcard(1, "스택은?", explanation = "후입선출"))
            app.graph.db.cache().put(HubRows.flashcard(2, "큐는?", explanation = "선입선출"))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.CARDS)
            press(app.getString(R.string.cards_start, 2))
            press(app.getString(R.string.cards_reveal))

            scenario.becomes(UNFOLDED)
            compose.onNodeWithTag(LIST_PANE).assertIsDisplayed()
            inReview("후입선출").assertExists()
            press(app.getString(R.string.cards_good))
            waitFor(app.getString(R.string.cards_left, 1))
            press(app.getString(R.string.cards_reveal))
            compose.goTo(Destination.HOME)
            compose.goTo(Destination.CARDS)

            scenario.becomes(AppShellTest.FOLDED)
            compose.onNodeWithTag(LIST_PANE).assertIsNotDisplayed()
            inReview("선입선출").assertExists()
            press(app.getString(R.string.cards_again_rating))
            waitFor(app.getString(R.string.cards_rated, 2))
        }
        assertEquals(2, runBlocking(Dispatchers.IO) { app.graph.db.outbox().inState("pending") }.count { it.entity == "recall" })
    }

    @Test
    fun `the question whether to quit a review stays asked, and its answer begins the other`() {
        runBlocking(Dispatchers.IO) {
            app.graph.db.cache().put(HubRows.flashcard(1, "스택은?"))
            app.graph.db.cache().put(HubRows.flashcard(2, "큐는?"))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.CARDS)
            press(app.getString(R.string.cards_start, 2))
            press(app.getString(R.string.cards_skip))
            inReview("큐는?").assertExists()
            press(app.getString(R.string.item_back))
            press(app.getString(R.string.cards_start, 2))
            waitFor(app.getString(R.string.cards_quit))

            scenario.becomes(UNFOLDED)
            waitFor(app.getString(R.string.cards_quit))
            compose.onNodeWithText(app.getString(R.string.cards_quit_yes)).performClick()

            compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(app.getString(R.string.cards_quit)).fetchSemanticsNodes().isEmpty() }
            inReview("스택은?").assertExists()
        }
    }

    private fun inReview(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag(CARDS_ROUND)))

    private fun press(text: String) {
        waitFor(text)
        compose.onNode(hasText(text) and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
    }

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
