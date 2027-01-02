package campuslife.android.keys

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.search.SearchRig
import campuslife.android.ui.SEARCH_FIELD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric

/** A folding keyboard that connects, falls asleep and connects again while the user types (#310 decision 4). */
@RunWith(AndroidJUnit4::class)
class KeyboardAttachedTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a keyboard that comes and goes leaves the activity, what has focus and what was typed`() {
        val running = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        try {
            val before = running.get()
            SearchRig(compose, app).searchButton().performClick()
            compose.onNode(hasTestTag(SEARCH_FIELD)).performTextInput("트리")

            for (has in listOf(true, false, true)) {
                running.configurationChange(Configuration(before.resources.configuration).attached(has))
                compose.waitForIdle()

                assertSame(before, running.get())
                compose.onNode(hasTestTag(SEARCH_FIELD)).assertIsFocused().assertTextContains("트리")
            }
        } finally {
            running.pause().stop().destroy()
        }
    }

    @Test
    fun `the activity takes what a keyboard changes, and nothing else, itself`() {
        val info = app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)

        // The system adds what every app takes itself.
        val own = ActivityInfo.CONFIG_KEYBOARD or ActivityInfo.CONFIG_KEYBOARD_HIDDEN or ActivityInfo.CONFIG_NAVIGATION
        val folding = ActivityInfo.CONFIG_SCREEN_SIZE or ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or ActivityInfo.CONFIG_SCREEN_LAYOUT or ActivityInfo.CONFIG_ORIENTATION
        assertEquals(own, info.configChanges and (own or folding))
    }
}

internal fun Configuration.attached(has: Boolean) = apply {
    keyboard = if (has) Configuration.KEYBOARD_QWERTY else Configuration.KEYBOARD_NOKEYS
    hardKeyboardHidden = if (has) Configuration.HARDKEYBOARDHIDDEN_NO else Configuration.HARDKEYBOARDHIDDEN_YES
    navigation = if (has) Configuration.NAVIGATION_TRACKBALL else Configuration.NAVIGATION_NONAV
}
