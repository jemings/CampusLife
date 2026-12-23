package campuslife.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The lines above a screen as the screen is made again. */
@RunWith(AndroidJUnit4::class)
class StatusAreaTest {
    @get:Rule
    val compose = createComposeRule()

    /** As a recording started from a notification while the window folds. */
    @Test
    fun `a line that begins first while the screen is made again is in sight, though the area was scrolled`() {
        val long = StatusLine("long") { Text("long", Modifier.fillMaxWidth().height(300.dp)) }
        var lines = listOf(long)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Column(Modifier.height(200.dp)) { StatusArea(lines) } }
        compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { by -> by(0f, 150f) }
        compose.waitForIdle()

        lines = listOf(StatusLine("new") { Box(Modifier.height(20.dp)) { Text("new") } }, long)
        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("new").assertIsDisplayed()
    }

    @Test
    fun `a line that begins below a long one is in sight where each is followed`() {
        val long = StatusLine("long") { Text("long", Modifier.fillMaxWidth().height(300.dp)) }
        val lines = mutableStateListOf(long)
        compose.setContent { Column(Modifier.height(200.dp)) { StatusArea(lines.toList(), each = true) } }
        compose.waitForIdle()

        compose.runOnIdle { lines += StatusLine("new") { Text("new") } }

        compose.onNodeWithText("new").assertIsDisplayed()
    }

    /** As "되돌리기" that goes while the line of a write that failed is not laid out yet (#236). */
    @Test
    fun `a line that begins is in sight though another leaves before the area went to it`() {
        val lines = mutableStateListOf(
            StatusLine("goes") { Text("goes", Modifier.height(50.dp)) },
            StatusLine("long") { Text("long", Modifier.fillMaxWidth().height(300.dp)) },
        )
        var laidOut by mutableStateOf(false)
        val held = Modifier.layout { measurable, room ->
            if (!laidOut) return@layout layout(0, 0) {}
            val placed = measurable.measure(room)
            layout(placed.width, placed.height) { placed.place(0, 0) }
        }
        compose.setContent { Column(Modifier.height(200.dp).then(held)) { StatusArea(lines.toList(), each = true) } }
        compose.waitForIdle()

        compose.runOnIdle { lines += StatusLine("new") { Text("new") } }
        compose.runOnIdle { lines.removeAt(0) }
        compose.runOnIdle { laidOut = true }

        compose.onNodeWithText("new").assertIsDisplayed()
    }

    /** The user has it then, and it goes to that line once they let go (#236, #265). */
    @Test
    fun `a line that begins as the user scrolls the area is in sight once they let go`() {
        val lines = mutableStateListOf(StatusLine("long") { Text("long", Modifier.fillMaxWidth().height(300.dp)) })
        compose.setContent { Column(Modifier.height(200.dp)) { StatusArea(lines.toList(), each = true) } }
        val held = drag()

        compose.runOnIdle { lines += StatusLine("new") { Text("new") } }
        compose.waitForIdle()
        assertEquals(held, scrolled())
        letGo()

        compose.onNodeWithText("new").assertIsDisplayed()
    }

    @Test
    fun `a line that began as the user scrolled the area and left before they let go moves it nowhere`() {
        val lines = mutableStateListOf(StatusLine("long") { Text("long", Modifier.fillMaxWidth().height(300.dp)) })
        compose.setContent { Column(Modifier.height(200.dp)) { StatusArea(lines.toList(), each = true) } }
        val held = drag()

        compose.runOnIdle { lines += StatusLine("new") { Text("new") } }
        compose.waitForIdle()
        compose.runOnIdle { lines.removeAt(1) }
        compose.waitForIdle()
        letGo()

        assertEquals(held, scrolled())
    }

    /** Takes hold of the area and keeps it; how far that scrolled it. */
    private fun drag(): Float {
        compose.onNode(hasScrollAction()).performTouchInput {
            down(center)
            moveBy(Offset(0f, -60f))
        }
        return scrolled().also { assertTrue("$it", it > 0f) }
    }

    private fun letGo() {
        compose.onNode(hasScrollAction()).performTouchInput {
            advanceEventTime(1_000)
            up()
        }
        compose.waitForIdle()
    }

    private fun scrolled(): Float = compose.onNode(hasScrollAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    @Test
    fun `a line that begins below another leaves the area where it is elsewhere`() {
        val long = StatusLine("long") { Text("long", Modifier.fillMaxWidth().height(300.dp)) }
        val lines = mutableStateListOf(long)
        compose.setContent { Column(Modifier.height(200.dp)) { StatusArea(lines.toList()) } }
        compose.waitForIdle()

        compose.runOnIdle { lines += StatusLine("new") { Text("new") } }

        compose.onNodeWithText("new").assertIsNotDisplayed()
    }
}
