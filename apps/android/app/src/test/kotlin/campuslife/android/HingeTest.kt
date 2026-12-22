package campuslife.android

import android.graphics.Rect
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.window.layout.FoldingFeature
import androidx.window.testing.layout.FoldingFeature
import androidx.window.testing.layout.TestWindowLayoutInfo
import androidx.window.testing.layout.WindowLayoutInfoPublisherRule
import campuslife.android.MainActivity.Destination
import campuslife.android.ui.AGENDA_CREATE
import campuslife.android.ui.AGENDA_LIST
import campuslife.android.ui.CREATE_SCREEN
import campuslife.android.ui.CREATE_TITLE
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.LIST_PANE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The app half folded as a book and as on a table (#15 decisions 1, 2 and 14); the activity is not made again for it. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h750dp-land")
class HingeTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val posture = WindowLayoutInfoPublisherRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `half folded as a book the two panes part at the hinge, and flat again each has half`() = inApp {
        for (destination in listOf(Destination.AGENDA, Destination.HOME)) {
            folds()
            compose.goTo(destination)
            compose.waitForIdle()
            val flat = side(LIST_PANE).right
            assertEquals("$destination", flat, side(DETAIL_PANE).left)

            folds(BOOK)
            assertEquals("$destination", 400f to 432f, side(LIST_PANE).right to side(DETAIL_PANE).left)

            // A crease in a flat screen parts nothing.
            folds(FoldingFeature(WINDOW, center = 416, state = FoldingFeature.State.FLAT, orientation = FoldingFeature.Orientation.VERTICAL))
            assertEquals("$destination", flat to flat, side(LIST_PANE).right to side(DETAIL_PANE).left)
        }
    }

    @Test
    fun `half folded as a book no destination has anything to press on the hinge`() = inApp {
        folds(BOOK)
        for (destination in Destination.entries) {
            compose.goTo(destination)
            compose.waitForIdle()
            assertHingeFree("$destination")
        }

        compose.goTo(Destination.HOME)
        compose.onNodeWithText(app.getString(R.string.home_note)).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        assertHingeFree("the quick note")
    }

    @Test
    fun `half folded as on a table there is a bar and one pane, and what is typed goes on through every posture`() = inApp {
        compose.goTo(Destination.AGENDA)
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("중간 ")

        folds(BOOK)
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("고사 ")
        folds(TABLE)
        compose.onAllNodes(more()).assertCountEquals(1)
        compose.onNodeWithTag(AGENDA_LIST).assertDoesNotExist()
        compose.onNodeWithTag(CREATE_SCREEN).assertIsDisplayed()
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("보고서")
        folds()

        compose.onAllNodes(more()).assertCountEquals(0)
        compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()
        assertEquals("중간 고사 보고서", app.graph.agenda.creator.form.value?.draft?.title)
    }

    @Test
    fun `half folded as on a table home is one column`() = inApp {
        compose.onAllNodes(hasScrollToNodeAction()).assertCountEquals(2)

        folds(TABLE)

        compose.onAllNodes(hasScrollToNodeAction()).assertCountEquals(1)
    }

    private fun inApp(test: () -> Unit) = ActivityScenario.launch(MainActivity::class.java).use {
        compose.waitForIdle()
        test()
    }

    private fun folds(vararg folds: FoldingFeature) {
        posture.overrideWindowLayoutInfo(TestWindowLayoutInfo(folds.toList()))
        compose.waitForIdle()
    }

    private fun side(pane: String) = compose.onNodeWithTag(pane).fetchSemanticsNode().boundsInRoot

    private fun assertHingeFree(what: String) {
        val pressed = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
        assertTrue(what, pressed.isNotEmpty())
        val over = pressed.filter { it.boundsInRoot.left < 432f && it.boundsInRoot.right > 400f }
        assertEquals(what, emptyList<String>(), over.map { "${it.boundsInRoot} ${it.config}" })
    }

    private companion object {
        val WINDOW = Rect(0, 0, 832, 750)

        /** A hinge as wide as some devices have, so that it has somewhere to be free. */
        val BOOK = FoldingFeature(WINDOW, center = 416, size = 32, orientation = FoldingFeature.Orientation.VERTICAL)
        val TABLE = FoldingFeature(WINDOW, orientation = FoldingFeature.Orientation.HORIZONTAL)
    }
}
