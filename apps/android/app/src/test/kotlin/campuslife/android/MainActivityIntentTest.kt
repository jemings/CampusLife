package campuslife.android

import android.content.Intent
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.data.CachedRow
import campuslife.android.ui.AGENDA_LIST
import campuslife.android.ui.ITEM_SCREEN
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a pre-class notification opens the app on recording, its course chosen`() {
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

    /** #117 decision 8: the tab and the Item open both come from the intent onCreate reads. */
    @Test
    fun `a reminder's notification opens the app on the 할 일 tab with its item`() {
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(CachedRow("item", ITEM, 1, ITEM_ROW)) }

        ActivityScenario.launch<MainActivity>(showItem(ITEM)).use {
            agendaTab().assertIsSelected()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(ITEM_SCREEN).assertExists()
            assertEquals(ITEM, app.graph.agenda.openItem.value)
        }
    }

    /** The same through onNewIntent, as a notification tapped while the app runs; an Item not here says so. */
    @Test
    fun `a reminder tapped while the app runs opens the 할 일 tab, and an item this device lacks says so until Back`() {
        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, showItem(ITEM)) }

            agendaTab().assertIsSelected()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(app.getString(R.string.item_missing)).fetchSemanticsNodes().isNotEmpty() }
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag(AGENDA_LIST).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    /** The tab is saved by name (#117 경계): a tab added to the row moves no screen a restore shows. */
    @Test
    fun `the tab shown is kept by its name when the screen is made again`() {
        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { scenario ->
            agendaTab().performScrollTo().performClick()
            agendaTab().assertIsSelected()

            scenario.recreate()

            agendaTab().assertIsSelected()
        }
        assertEquals(MainActivity.Destination.AGENDA, MainActivity.destinationNamed("AGENDA"))
        assertNull(MainActivity.destinationNamed("5"))
    }

    /** The "할 일" tab: a task's kind on the Item screen has the same name. */
    private fun agendaTab() = compose.onNode(hasText(app.getString(R.string.tab_agenda)) and isSelectable())

    private fun showItem(id: String): Intent =
        Intent(app, MainActivity::class.java).setAction(AlarmScheduler.ACTION_SHOW_ITEM).putExtra(AlarmScheduler.EXTRA_ITEM_ID, id)

    private companion object {
        const val COURSE = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val ITEM_ROW = """{"id":"$ITEM","kind":"task","schema_version":1,"title":"보고서","fields":{"progress":"planned"},"rev":1}"""
    }
}
