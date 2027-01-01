package campuslife.android

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.data.CachedRow
import campuslife.android.ui.ITEM_SCREEN
import campuslife.android.ui.SEARCH_FIELD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * The activity as an intent opens it: the wiring from the intent to the tab shown. An intent handed to a running activity
 * is MainActivityTest's: onNewIntent sets the activity's intent, and ActivityScenario then no longer finds its activity.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityIntentTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a pre-class notification opens the app on recording, its course chosen`() {
        val intent = Intent(app, MainActivity::class.java)
            .setAction(AlarmScheduler.ACTION_RECORD)
            .putExtra(AlarmScheduler.EXTRA_COURSE_ID, COURSE)

        ActivityScenario.launch<MainActivity>(intent).use {
            compose.place(MainActivity.Destination.RECORD).assertIsSelected()
            assertEquals(COURSE, app.graph.record.course.value)
        }
        // Opening on recording chooses the course; only the user's tap starts the recording (D19).
        assertNull(shadowOf(app).nextStartedService)
    }

    /** As a new one in its place has no saved state, and one more over it an older one, once the process is gone. */
    @Test
    fun `whatever opens the app comes to the activity there is`() {
        val info = app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)

        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, info.launchMode)
    }

    /** #117 decision 8: the tab and the Item open both come from the intent onCreate reads. */
    @Test
    fun `a reminder's notification opens the app on the 할 일 tab with its item`() {
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(CachedRow("item", ITEM, 1, ITEM_ROW)) }
        val intent = Intent(app, MainActivity::class.java)
            .setAction(AlarmScheduler.ACTION_SHOW_ITEM)
            .putExtra(AlarmScheduler.EXTRA_ITEM_ID, ITEM)

        ActivityScenario.launch<MainActivity>(intent).use {
            compose.place(MainActivity.Destination.AGENDA).assertIsSelected()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(ITEM_SCREEN).assertExists()
            assertEquals(ITEM, app.graph.agenda.openItem.value)
        }
    }

    /** The activity has its first intent again, by which ActivityScenario finds it. */
    @Test
    fun `a notification that comes while searching leaves the search for its own tab`() {
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(CachedRow("item", ITEM, 1, ITEM_ROW)) }
        val reminder = Intent(AlarmScheduler.ACTION_SHOW_ITEM).putExtra(AlarmScheduler.EXTRA_ITEM_ID, ITEM)
        ActivityScenario.launch(MainActivity::class.java).use {
            for ((intent, tab) in listOf(reminder to MainActivity.Destination.AGENDA, Intent(MainActivity.ACTION_SHOW_RECORDING) to MainActivity.Destination.RECORD)) {
                compose.onNode(hasContentDescription(app.getString(R.string.search))).performClick()
                compose.onNodeWithTag(SEARCH_FIELD).assertExists()

                it.onActivity { shown ->
                    val first = shown.intent
                    shown.onNewIntent(intent)
                    shown.intent = first
                }

                compose.onNodeWithTag(SEARCH_FIELD).assertDoesNotExist()
                compose.place(tab).assertIsSelected()
            }
            assertEquals(ITEM, app.graph.agenda.openItem.value)
        }
    }

    private companion object {
        const val COURSE = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val ITEM_ROW = """{"id":"$ITEM","kind":"task","schema_version":1,"title":"보고서","fields":{"progress":"planned"},"rev":1}"""
    }
}
