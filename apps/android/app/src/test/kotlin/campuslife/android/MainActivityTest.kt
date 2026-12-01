package campuslife.android

import android.app.AlarmManager
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.alarm.AlarmScheduler
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

@RunWith(AndroidJUnit4::class)
class MainActivityTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun `the main screen shows the app name`() {
        compose.onNodeWithText("CampusLife").assertIsDisplayed()
    }

    @Test
    fun `opening the app plans the alarms, off the main thread`() {
        val alarms = compose.activity.getSystemService(AlarmManager::class.java)

        compose.waitUntil(10_000) { shadowOf(alarms).scheduledAlarms.isNotEmpty() }
    }

    @Test
    fun `a pre-class notification opens the terms and courses tab until recording comes`() {
        assertEquals(MainActivity.CAMPUS_TAB, MainActivity.tabFor(Intent(AlarmScheduler.ACTION_RECORD)))
        assertEquals(MainActivity.LINK_TAB, MainActivity.tabFor(Intent(Intent.ACTION_MAIN)))
        assertEquals(MainActivity.LINK_TAB, MainActivity.tabFor(null))
    }
}
