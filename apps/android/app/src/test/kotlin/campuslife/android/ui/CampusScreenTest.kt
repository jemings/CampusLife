package campuslife.android.ui

import android.content.Context
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CampusScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ModelStore
    private val db: CampusLifeDatabase get() = store.db
    private lateinit var campus: Campus
    private lateinit var model: CampusModel

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        campus = Campus(UserData(db))
        val settings = AlarmSettings(context.getSharedPreferences("campus-screen-test", Context.MODE_PRIVATE))
        model = CampusModel(campus, settings, {}, store.scope())
    }

    @After
    fun close() {
        store.close()
    }

    @Test
    fun `a draft being typed survives the screen being recreated`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { CampusScreen(ONE_PANE, model) }
        compose.onNodeWithText(context.getString(R.string.campus_add_course)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.campus_title)).performTextInput("자료구조")

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("자료구조").assertIsDisplayed()
    }

    @Test
    fun `a course typed with a weekly slot is saved, and the list shows it`() {
        compose.setContent { CampusScreen(ONE_PANE, model) }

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

    @Test
    fun `a new course saved after its first slot was removed closes the editor, and is saved once`() {
        removeFirstSlot(CampusModel.Editing.Course(null, TWO_SLOTS))

        press(R.string.campus_save, CampusModel.Notice.SAVED)

        assertNull(model.forms.value.shown)
        assertEquals(listOf(listOf(3)), saved().map { course -> course.fields.scheduleSlots!!.flatMap { it.weekdays } })
    }

    /** The same with a keyboard that marks nothing. */
    @Test
    fun `a new course saved after its first slot was tapped and removed closes the editor`() {
        removeFirstSlot(CampusModel.Editing.Course(null, TWO_SLOTS), marked = false)

        press(R.string.campus_save, CampusModel.Notice.SAVED)

        assertNull(model.forms.value.shown)
        assertEquals(1, saved().size)
    }

    @Test
    fun `a course saved after its first slot was removed closes the editor`() {
        removeFirstSlot(stored())

        press(R.string.campus_save, CampusModel.Notice.SAVED)

        assertNull(model.forms.value.shown)
        assertEquals(listOf(listOf(3)), saved().map { course -> course.fields.scheduleSlots!!.flatMap { it.weekdays } })
    }

    @Test
    fun `취소 closes the editor of a new course whose first slot was removed`() {
        removeFirstSlot(CampusModel.Editing.Course(null, TWO_SLOTS))

        press(R.string.campus_cancel)

        assertNull(model.forms.value.shown)
        assertEquals(0, saved().size)
    }

    @Test
    fun `취소 closes the editor of a course whose first slot was removed, and it keeps both`() {
        removeFirstSlot(stored())

        press(R.string.campus_cancel)

        assertNull(model.forms.value.shown)
        assertEquals(2, saved().single().fields.scheduleSlots!!.size)
    }

    @Test
    fun `휴지통으로 이동 closes the editor of a course whose first slot was removed`() {
        removeFirstSlot(stored())

        press(R.string.trash_throw)

        compose.waitUntil(5_000) { model.forms.value.shown == null }
        assertEquals(0, saved().size)
    }

    /** Taps the first slot's start, whose word the keyboard marks when [marked], and removes the slot: the second moves up. */
    private fun removeFirstSlot(course: CampusModel.Editing.Course, marked: Boolean = true) {
        lateinit var view: View
        model.edit(course)
        compose.setContent {
            view = LocalView.current
            CampusScreen(ONE_PANE, model)
        }
        compose.onNode(hasSetTextAction() and hasText("09:00")).performScrollTo().performClick()
        if (marked) compose.ime(view) { setComposingRegion(0, 5) }
        compose.onAllNodesWithText(context.getString(R.string.campus_remove_slot))[0].performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and hasText("09:00")).assertDoesNotExist()
    }

    /** Presses [button] and waits for what it did, then for what the screen does as the editor goes. */
    private fun press(button: Int, notice: CampusModel.Notice? = null) {
        compose.onNodeWithText(context.getString(button)).performScrollTo().performClick()
        compose.waitUntil(5_000) { model.forms.value.done == notice }
        compose.waitForIdle()
    }

    private fun stored(): CampusModel.Editing.Course {
        model.edit(CampusModel.Editing.Course(null, TWO_SLOTS))
        model.save()
        val course = saved().single()
        return CampusModel.Editing.Course(course.id, CourseDraft.of(course))
    }

    private fun saved(): List<Campus.Course> = runBlocking { campus.observe().first() }.courses

    private companion object {
        val TWO_SLOTS = CourseDraft(
            title = "자료구조",
            slots = listOf(
                SlotDraft(setOf(1), "09:00", "10:15", "2026-03-02", "2026-06-19"),
                SlotDraft(setOf(3), "13:00", "14:15", "2026-03-02", "2026-06-19"),
            ),
        )
    }
}
