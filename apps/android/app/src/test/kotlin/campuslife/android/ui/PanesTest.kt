package campuslife.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import campuslife.android.keys.LocalDoers
import campuslife.android.keys.doers
import campuslife.android.keys.press
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Two panes side by side or one at a time (#15 decision 14), in a window of 832dp whose first 96 a rail takes. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h750dp-land")
class PanesTest {
    @get:Rule
    val compose = createComposeRule()

    private val restoration = StateRestorationTester(compose)
    private var layout by mutableStateOf(TWO_PANES)
    private var detailOpen by mutableStateOf(false)

    @Test
    fun `without a hinge each pane has half`() {
        show()

        assertEquals(96f to 464f, sides(LIST_PANE))
        assertEquals(464f to 832f, sides(DETAIL_PANE))
    }

    /** The hinge is told by where it is in the window, not in the panes. */
    @Test
    fun `the panes part at a hinge that parts the window, and leave it free`() {
        layout = TWO_PANES.copy(hinge = hinge(400f, 432f))
        show()

        assertEquals(96f to 400f, sides(LIST_PANE))
        assertEquals(432f to 832f, sides(DETAIL_PANE))
    }

    @Test
    fun `a hinge that is not within the panes leaves each its half`() {
        layout = TWO_PANES.copy(hinge = hinge(40f, 60f))
        show()

        assertEquals(96f to 464f, sides(LIST_PANE))
        assertEquals(464f to 832f, sides(DETAIL_PANE))
    }

    @Test
    fun `one pane has the list, or the detail once it is open, over the whole width`() {
        layout = ONE_PANE
        show()
        assertEquals(96f to 832f, sides(LIST_PANE))
        compose.onNodeWithText("상세 0").assertDoesNotExist()

        change { detailOpen = true }

        assertEquals(96f to 832f, sides(DETAIL_PANE))
        compose.onNodeWithText("목록 0").assertDoesNotExist()
    }

    @Test
    fun `a pane that is hidden does nothing for a key, and comes to do it as it shows`() {
        layout = ONE_PANE
        val doers = doers()
        val done = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalDoers provides doers) {
                Panes(layout, detailOpen, list = { Does(Act.SAVE) { done += "목록" } }, detail = { Does(Act.PAGE_NEXT) { done += "상세" } })
            }
        }
        fun press(act: Act) = compose.runOnIdle { doers.press(act) }

        assertTrue(press(Act.SAVE))
        assertFalse(press(Act.PAGE_NEXT))
        compose.runOnIdle { detailOpen = true }
        assertFalse(press(Act.SAVE))
        assertTrue(press(Act.PAGE_NEXT))

        assertEquals(listOf("목록", "상세"), done)
    }

    @Test
    fun `one pane lies on the wider side of a hinge`() {
        layout = ONE_PANE.copy(hinge = hinge(400f, 432f))
        show()

        assertEquals(432f to 832f, sides(LIST_PANE))
    }

    @Test
    fun `a pane keeps its state as the other comes and goes, the hinge moves, and the screen is made again`() {
        detailOpen = true
        show()
        compose.onNodeWithText("상세 0").performClick()
        compose.onNodeWithText("목록 0").performClick()

        change { layout = TWO_PANES.copy(hinge = hinge(400f, 432f)) }
        compose.onNodeWithText("목록 1").assertExists()
        change { layout = ONE_PANE }
        compose.onNodeWithText("상세 1").performClick()
        restoration.emulateSavedInstanceStateRestore()
        change { layout = TWO_PANES }
        compose.onNodeWithText("상세 2").assertExists()

        // Nothing open leaves the list, as it stands beside the detail.
        compose.onNodeWithText("목록", substring = true).performClick()
        change {
            detailOpen = false
            layout = ONE_PANE
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("목록 1").assertExists()
    }

    /** Without it a screen reader goes across both panes line by line. */
    @Test
    fun `a screen reader reads one pane to its end before the other`() {
        show()

        for (pane in listOf(LIST_PANE, DETAIL_PANE)) {
            assertEquals(true, compose.onNodeWithTag(pane).fetchSemanticsNode().config.getOrElse(SemanticsProperties.IsTraversalGroup) { false })
        }
    }

    @Test
    fun `what is alone lies on the wider side of a hinge, and without one over the whole width`() {
        var hinge by mutableStateOf<Rect?>(null)
        compose.setContent {
            Box(Modifier.padding(start = 96.dp)) { Box(Modifier.besideHinge(hinge).fillMaxSize().testTag("alone")) }
        }
        assertEquals(96f to 832f, sides("alone"))

        for ((at, expected) in listOf(
            hinge(400f, 432f) to (432f to 832f),
            hinge(600f, 600f) to (96f to 600f),
            hinge(90f, 110f) to (110f to 832f),
            hinge(40f, 60f) to (96f to 832f),
        )) {
            change { hinge = at }
            assertEquals("$at", expected, sides("alone"))
        }
    }

    private fun show() = restoration.setContent {
        Box(Modifier.padding(start = 96.dp)) { Panes(layout, detailOpen, list = { Counter("목록") }, detail = { Counter("상세") }) }
    }

    @Composable
    private fun Counter(name: String) {
        var count by rememberSaveable { mutableIntStateOf(0) }
        Button(onClick = { count++ }, Modifier.fillMaxWidth()) { Text("$name $count") }
    }

    private fun change(to: () -> Unit) {
        compose.runOnIdle(to)
        compose.waitForIdle()
    }

    private fun sides(tag: String): Pair<Float, Float> = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.let { it.left to it.right }

    private fun hinge(left: Float, right: Float) = Rect(left, 0f, right, 750f)
}
