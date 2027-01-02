package campuslife.android.keys

import android.view.KeyEvent
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.RigGround
import campuslife.android.goTo
import campuslife.android.ui.TestClock
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** "데이터 백업" over the settings, which only an app that can connect to GitHub has. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = FOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
class BackupKeysTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val gitHub = FakeGitHub()

    /** Opens "데이터 백업" of an app that can connect to GitHub, and has [then] happen there, [back] being the button that is gone to. */
    private fun inBackup(then: (ActivityScenario<MainActivity>, back: SemanticsMatcher) -> Unit) {
        val ground = RigGround(GitHubRig(gitHub, File(app.noBackupFilesDir, "unused"), TestClock { Instant.now() }))
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, gitHub = ground)))
        val open = hasText(app.getString(R.string.backup_open)) and hasClickAction()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.SETTINGS)
            compose.onNode(open).performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.backup_connect))).fetchSemanticsNodes().isNotEmpty() }
            then(scenario, open)
        }
    }

    private fun ActivityScenario<MainActivity>.press(code: Int, meta: Int = 0): Boolean {
        var isTaken = false
        onActivity { isTaken = it.press(code, meta) }
        compose.waitForIdle()
        return isTaken
    }

    @Test
    fun `Esc goes back from the data backup to the settings, and no further`() = inBackup { scenario, open ->
        assertTrue(scenario.press(KeyEvent.KEYCODE_ESCAPE))
        compose.onNode(open).assertExists()
        assertTrue(scenario.press(KeyEvent.KEYCODE_ESCAPE))

        scenario.onActivity { assertEquals(Destination.SETTINGS to false, it.shown to it.isFinishing) }
    }

    @Test
    fun `a changed key goes from the data backup to where it leads, and the key before does nothing there`() = inBackup { scenario, _ ->
        compose.runOnIdle { app.graph.shortcuts.give(mapOf(Act.GO_RECORD to listOf(KeyChord(KeyEvent.KEYCODE_J, ctrl = true)))) }

        assertFalse(scenario.press(KeyEvent.KEYCODE_2, CTRL))
        compose.onNode(hasText(app.getString(R.string.backup_connect))).assertExists()
        assertTrue(scenario.press(KeyEvent.KEYCODE_J, CTRL))

        scenario.onActivity { assertEquals(Destination.RECORD, it.shown) }
    }
}
