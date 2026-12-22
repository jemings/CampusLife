package campuslife.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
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
