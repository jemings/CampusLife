package campuslife.android.keys

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.data.CachedRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals

/** The app as its user has it with a keyboard. Whatever shows as a key is pressed, each act is one thing's alone. */
internal class KeysRig(private val compose: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>) {
    val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    val graph get() = app.graph

    /** Whether the app took [code]. */
    fun press(code: Int, meta: Int = 0, repeat: Int = 0): Boolean {
        compose.waitForIdle()
        assertEquals("acts that two things on the screen do", emptySet<Act>(), compose.activity.doers.doubled)
        return compose.runOnIdle { compose.activity.press(code, meta, repeat) }.also { compose.waitForIdle() }
    }

    fun put(vararg rows: CachedRow) = runBlocking(Dispatchers.IO) { for (row in rows) graph.db.cache().put(row) }

    fun until(holds: () -> Boolean) {
        compose.waitUntil(10_000, holds)
        compose.waitForIdle()
    }

    fun on(what: SemanticsMatcher): SemanticsNodeInteraction {
        until { compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNode(what)
    }

    fun button(text: Int) = hasText(app.getString(text)) and hasClickAction()

    fun type(what: SemanticsMatcher, text: String) {
        on(what).requestFocus()
        on(what).performTextInput(text)
        compose.waitForIdle()
    }

    /** As after a key: a touch leaves no button the focus. */
    fun untouched() = compose.runOnUiThread { compose.activity.touchMode(false) }

    fun does(work: () -> Unit) {
        compose.runOnIdle(work)
        compose.waitForIdle()
    }
}
