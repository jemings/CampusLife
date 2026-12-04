package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import org.junit.After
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
}
