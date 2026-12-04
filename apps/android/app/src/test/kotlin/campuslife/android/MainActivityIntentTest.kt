package campuslife.android

import android.content.Intent
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.alarm.AlarmScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The activity as an intent opens it: the wiring from the intent to the tab shown. */
@RunWith(AndroidJUnit4::class)
class MainActivityIntentTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun `a pre-class notification opens the app on recording, its course chosen`() {
        val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
        val intent = Intent(app, MainActivity::class.java)
            .setAction(AlarmScheduler.ACTION_RECORD)
            .putExtra(AlarmScheduler.EXTRA_COURSE_ID, COURSE)

        ActivityScenario.launch<MainActivity>(intent).use {
            compose.onNodeWithText(app.getString(R.string.tab_record)).assertIsSelected()
            assertEquals(COURSE, app.graph.record.course.value)
        }
        // Opening on recording chooses the course; only the user's tap starts the recording (D19).
        assertNull(shadowOf(app).nextStartedService)
    }

    private companion object {
        const val COURSE = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    }
}
