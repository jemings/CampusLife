package campuslife.android.keys

import android.view.KeyEvent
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

    @Test
    fun `Esc goes back from the data backup to the settings, and no further`() {
        val ground = RigGround(GitHubRig(gitHub, File(app.noBackupFilesDir, "unused"), TestClock { Instant.now() }))
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, gitHub = ground)))
        val open = hasText(app.getString(R.string.backup_open)) and hasClickAction()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun esc() = scenario.onActivity { assertTrue(it.press(KeyEvent.KEYCODE_ESCAPE)) }.also { compose.waitForIdle() }
            compose.goTo(Destination.SETTINGS)
            compose.onNode(open).performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.backup_connect))).fetchSemanticsNodes().isNotEmpty() }

            esc()
            compose.onNode(open).assertExists()
            esc()

            scenario.onActivity { assertEquals(Destination.SETTINGS to false, it.shown to it.isFinishing) }
        }
    }
}
