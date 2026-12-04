package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.alarm.AlarmSettings
import campuslife.android.campus.Campus
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.UserData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CampusScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: CampusLifeDatabase
    private lateinit var campus: Campus
    private lateinit var model: CampusModel

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        campus = Campus(UserData(db))
        val settings = AlarmSettings(context.getSharedPreferences("campus-screen-test", Context.MODE_PRIVATE))
        model = CampusModel(campus, settings, {}, scope)
    }

    /** Stopped before the store closes, so no collector of it runs a query on a closed store into a later test. */
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @After
    fun close() {
        scope.cancel()
        db.close()
    }

    @Test
    fun `a draft being typed survives the screen being recreated`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { CampusScreen(model) }
        compose.onNodeWithText(context.getString(R.string.campus_add_course)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.campus_title)).performTextInput("자료구조")

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("자료구조").assertIsDisplayed()
    }

    @Test
    fun `a course typed with a weekly slot is saved, and the list shows it`() {
        compose.setContent { CampusScreen(model) }

        compose.onNodeWithText(context.getString(R.string.campus_add_course)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.campus_title)).performTextInput("자료구조")
        compose.onNodeWithText(context.getString(R.string.campus_add_slot)).performScrollTo().performClick()
        compose.onNodeWithText("월").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.campus_slot_start)).performScrollTo().performTextInput("09:00")
        compose.onNodeWithText(context.getString(R.string.campus_slot_end)).performScrollTo().performTextInput("10:15")
        compose.onNodeWithText(context.getString(R.string.campus_slot_from)).performScrollTo().performTextInput("2026-03-02")
        compose.onNodeWithText(context.getString(R.string.campus_slot_until)).performScrollTo().performTextInput("2026-06-19")
        compose.onNodeWithText(context.getString(R.string.campus_save)).performScrollTo().performClick()

        compose.waitUntil(5_000) { compose.onAllNodesWithText("월 09:00–10:15").fetchSemanticsNodes().isNotEmpty() }
        val saved = runBlocking { campus.observe().first() }.courses.single()
        assertEquals("자료구조" to listOf(1), saved.title to saved.fields.scheduleSlots!!.single().weekdays)
    }
}
