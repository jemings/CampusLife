package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var rig: SettingsRig? = null

    @After
    fun close() {
        rig?.close()
    }

    @Test
    fun `a phone with no screen lock is warned of`() {
        val rig = SettingsRig(folder.root, secure = false).also { rig = it }
        rig.model.load()

        compose.setContent { SettingsScreen(rig.model) }

        compose.onNodeWithText(context.getString(R.string.device_not_secure)).assertIsDisplayed()
    }

    @Test
    fun `clearing downloaded material empties the copies from the Hub and leaves the originals`() {
        val rig = SettingsRig(folder.root).also { rig = it }
        val sha = rig.committed("abc")
        val copy = rig.copy("22".repeat(32))
        rig.model.load()
        compose.setContent { SettingsScreen(rig.model) }

        compose.onNodeWithText(context.getString(R.string.settings_clear_copies)).performScrollTo().performClick()

        compose.onNodeWithText(context.getString(R.string.settings_copies_cleared)).assertIsDisplayed()
        assertFalse(copy.exists())
        assertTrue(rig.files.has(sha))
    }

    @Test
    fun `free up space warns of copies only on the laptop before it drops them`() {
        val rig = SettingsRig(folder.root).also { rig = it }
        val sha = rig.committed("abc")
        rig.model.load()
        compose.setContent { SettingsScreen(rig.model) }

        compose.onNodeWithText(context.getString(R.string.settings_free)).performScrollTo().performClick()

        compose.onNodeWithText(context.getString(R.string.settings_free_not_backed_up, 1)).assertIsDisplayed()
        assertTrue(rig.files.has(sha))

        compose.onNodeWithText(context.getString(R.string.settings_free_confirm)).performClick()

        compose.onNodeWithText(context.getString(R.string.settings_freed, 1)).assertIsDisplayed()
        assertFalse(rig.files.has(sha))
    }

    @Test
    fun `free up space warns of copies only the previous Hub acknowledged`() {
        val rig = SettingsRig(folder.root).also { rig = it }
        rig.committed("abc")
        rig.movedHub()
        rig.model.load()
        compose.setContent { SettingsScreen(rig.model) }

        compose.onNodeWithText(context.getString(R.string.settings_free)).performScrollTo().performClick()

        compose.onNodeWithText(context.getString(R.string.settings_free_previous_hub, 1)).assertIsDisplayed()
    }

    @Test
    fun `a retention is kept once confirmed, not as each digit is typed, and never under a day`() {
        val rig = SettingsRig(folder.root).also { rig = it }
        rig.model.load()
        compose.setContent { SettingsScreen(rig.model) }
        val field = compose.onNode(hasSetTextAction())

        // On the way to 14: a pass in between must not take 1 day for the retention.
        field.performTextReplacement("1")
        assertEquals(7, rig.settings.retentionDays)

        field.performTextReplacement("14")
        field.performImeAction()
        assertEquals(14, rig.settings.retentionDays)

        field.performTextReplacement("0")
        field.performImeAction()
        assertEquals(14, rig.settings.retentionDays)
    }

    @Test
    fun `a retention is kept as the user leaves the field`() {
        val rig = SettingsRig(folder.root).also { rig = it }
        rig.model.load()
        lateinit var focus: FocusManager
        compose.setContent {
            focus = LocalFocusManager.current
            SettingsScreen(rig.model)
        }
        val field = compose.onNode(hasSetTextAction())

        field.performClick()
        field.performTextReplacement("30")
        assertEquals(7, rig.settings.retentionDays)
        compose.runOnIdle { focus.clearFocus() }
        compose.waitForIdle()

        assertEquals(30, rig.settings.retentionDays)
    }
}
