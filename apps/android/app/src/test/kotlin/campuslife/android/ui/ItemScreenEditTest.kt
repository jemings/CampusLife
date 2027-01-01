package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.agenda.ItemEdits
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.hold
import campuslife.wire.Patch
import campuslife.wire.Progress
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * The Item screen's edits over the real tab model (#117 decisions 6, 9): what each press queues, with the `seen` the
 * screen drew, and what it refuses before the Outbox.
 */
@RunWith(AndroidJUnit4::class)
class ItemScreenEditTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Wednesday 2026-03-04 10:00 in Seoul. */
    private val clock = Clock.fixed(Instant.parse("2026-03-04T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var store: ModelStore
    private lateinit var model: AgendaModel

    /** What the model's scope did not catch: a crash of the app, which has no handler there. */
    private val uncaught = ConcurrentLinkedQueue<Throwable>()

    @Before
    fun open() {
        store = ModelStore(
            Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path).allowMainThreadQueries().build(),
        )
        model = AgendaModel(UserData(store.db), clock, store.scope(context = CoroutineExceptionHandler { _, thrown -> uncaught += thrown }))
        // Held out of time order: the screen shows them sorted, a write compares the array as held.
        pull(item(TASK, "보고서", "task", """{"progress":"planned","reminders":$HELD}""", "\"2026-03-05T01:00:00.000Z\""))
    }

    @After
    fun close() = store.close()

    @Test
    fun `a task's progress chosen on its screen is sent over the progress shown, among six values and no none`() {
        show(TASK)

        for (progress in listOf(R.string.progress_inbox, R.string.progress_planned, R.string.progress_blocked, R.string.progress_completed)) {
            compose.onNodeWithText(text(progress)).assertExists()
        }
        compose.onNodeWithText(text(R.string.progress_cancelled)).assertExists()
        compose.onNodeWithText(text(R.string.item_progress_none)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.progress_in_progress)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("planned")), JsonPrimitive("in_progress"))), sentPatches().single().set)
    }

    @Test
    fun `an assignment's progress can be none, and one it lacks is seen as none`() {
        pull(item(ASSIGNMENT, "과제", "assignment", OF_COURSE, "\"2026-03-05T01:00:00.000Z\""))
        show(ASSIGNMENT)

        compose.onNodeWithText(text(R.string.progress_blocked)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonNull), JsonPrimitive("blocked"))), sentPatches().single().set)

        compose.waitUntil(TIMEOUT) { (view(ASSIGNMENT).row["fields"] as JsonObject)["progress"] == JsonPrimitive("blocked") }
        compose.onNodeWithText(text(R.string.item_progress_none)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 2 }
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("blocked")), JsonNull)), sentPatches().last().set)
    }

    @Test
    fun `a reminder removed on the screen is sent over the array as held, not as shown`() {
        show(TASK)
        // Shown in time order.
        compose.onNodeWithText("2026-03-04 21:00").assertExists()

        compose.onNodeWithContentDescription(context.getString(R.string.item_reminder_remove, "2026-03-04 21:00")).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(mapOf(REMINDERS to SetEntry(Seen.Value(json(HELD)), json("""["2026-03-05T00:00:00.000Z"]"""))), sentPatches().single().set)
    }

    @Test
    fun `a reminder added on the screen goes after the ones held, over the array as held`() {
        show(TASK)

        type(ITEM_REMINDER_DATE, "2026-03-05")
        type(ITEM_REMINDER_TIME, "08:00")
        compose.onNodeWithText(text(R.string.item_reminder_add)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        val added = """["2026-03-05T00:00:00.000Z","2026-03-04T12:00:00.000Z","2026-03-04T23:00:00.000Z"]"""
        assertEquals(mapOf(REMINDERS to SetEntry(Seen.Value(json(HELD)), json(added))), sentPatches().single().set)
    }

    @Test
    fun `a reminder the Item has, or one that is no time, is refused on the screen and never written`() {
        show(TASK)

        type(ITEM_REMINDER_DATE, "2026-03-05")
        type(ITEM_REMINDER_TIME, "09:00")
        compose.onNodeWithText(text(R.string.item_reminder_add)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_refused_already_there)).fetchSemanticsNodes().isNotEmpty() }

        type(ITEM_REMINDER_TIME, "9시")
        compose.onNodeWithText(text(R.string.item_reminder_add)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_refused_not_a_time)).fetchSemanticsNodes().isNotEmpty() }

        compose.waitForIdle()
        assertEquals(emptyList<Patch>(), sentPatches())
    }

    /** moved/by_the_length_of_an_instant_move: the reminders move by the due time's two hours, in their own order. */
    @Test
    fun `a due time moved on the screen proposes its reminders moved by Wire's rule, and saves both in one patch`() {
        show(TASK)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()
        compose.onNodeWithTag(ITEM_DUE_TIME).assertExists()

        type(ITEM_DUE_TIME, "12:00")
        compose.waitUntil(TIMEOUT) {
            compose.onAllNodesWithText(context.getString(R.string.item_due_moved, "2026-03-04 23:00, 2026-03-05 11:00")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(
            mapOf(
                DUE to SetEntry(Seen.Value(JsonPrimitive("2026-03-05T01:00:00.000Z")), JsonPrimitive("2026-03-05T03:00:00.000Z")),
                REMINDERS to SetEntry(Seen.Value(json(HELD)), json("""["2026-03-05T02:00:00.000Z","2026-03-04T14:00:00.000Z"]""")),
            ),
            sentPatches().single().set,
        )
    }

    /** late/after_a_due_instant: the reminders left after the due time are warned of before it is saved. */
    @Test
    fun `a due time moved before its reminders, left where they are, warns of the late ones and saves the due time alone`() {
        show(TASK)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()
        compose.onNodeWithTag(ITEM_DUE_MOVE_REMINDERS).performScrollTo().performClick()

        type(ITEM_DUE_DATE, "2026-03-04")
        type(ITEM_DUE_TIME, "20:00")
        compose.waitUntil(TIMEOUT) {
            compose.onAllNodesWithText(context.getString(R.string.item_due_late, "2026-03-04 21:00, 2026-03-05 09:00")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(
            mapOf(DUE to SetEntry(Seen.Value(JsonPrimitive("2026-03-05T01:00:00.000Z")), JsonPrimitive("2026-03-04T11:00:00.000Z"))),
            sentPatches().single().set,
        )
    }

    @Test
    fun `an all-day due date is typed as a date in its own zone, and its shape is changed on the form`() {
        pull(item(ASSIGNMENT, "보고서", "assignment", OF_COURSE, """{"date":"2026-03-05","tz":"America/New_York"}""", allDay = true))
        show(ASSIGNMENT)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()

        compose.onNodeWithTag(ITEM_DUE_TIME).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_due_shape)).assertExists()
        type(ITEM_DUE_DATE, "2026-03-06")
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(
            mapOf(DUE to SetEntry(Seen.Value(json("""{"date":"2026-03-05","tz":"America/New_York"}""")), json("""{"date":"2026-03-06","tz":"America/New_York"}"""))),
            sentPatches().single().set,
        )
    }

    /** D18: each write's `seen` is what the screen drew, though a newer value arrived since. */
    @Test
    fun `the editor sends as seen the progress and the due time drawn, and the reminders as the drawn array held them`() {
        val drawn = view(TASK)
        pull(item(TASK, "보고서", "task", """{"progress":"blocked","reminders":["2026-03-06T00:00:00.000Z"]}""", "\"2026-03-06T01:00:00.000Z\""))
        runBlocking { withTimeout(TIMEOUT) { model.items.filterNotNull().first { items -> items.any { it.id == TASK && it.row["due_at"] == JsonPrimitive("2026-03-06T01:00:00.000Z") } } } }

        model.editor.setProgress(drawn, Progress.COMPLETED)
        model.editor.removeReminder(drawn, Instant.parse("2026-03-04T12:00:00Z"))
        model.editor.startDue(drawn)
        model.editor.moveRemindersWithDue(false)
        model.editor.typeDue("2026-03-05", "11:00")
        model.editor.saveDue(drawn)

        val sent = sentPatches()
        assertEquals(SetEntry(Seen.Value(JsonPrimitive("planned")), JsonPrimitive("completed")), sent[0].set[PROGRESS])
        assertEquals(SetEntry(Seen.Value(json(HELD)), json("""["2026-03-05T00:00:00.000Z"]""")), sent[1].set[REMINDERS])
        assertEquals(SetEntry(Seen.Value(JsonPrimitive("2026-03-05T01:00:00.000Z")), JsonPrimitive("2026-03-05T02:00:00.000Z")), sent[2].set[DUE])
    }

    @Test
    fun `the last reminder removed leaves none, and a due time that does not read is refused`() {
        pull(item(OTHER, "읽기", "task", """{"progress":"planned","reminders":["2026-03-05T00:00:00.000Z"]}""", "\"2026-03-05T01:00:00.000Z\""))
        val shown = view(OTHER)

        model.editor.removeReminder(shown, Instant.parse("2026-03-05T00:00:00Z"))
        model.editor.startDue(shown)
        model.editor.typeDue("2026-03-05", "")
        model.editor.saveDue(shown)

        assertEquals(SetEntry(Seen.Value(json("""["2026-03-05T00:00:00.000Z"]""")), JsonNull), sentPatches().single().set[REMINDERS])
        assertEquals(ItemEditor.Refused(OTHER, ItemEdits.Refusal.NOT_A_TIME), model.editor.refusal.value)
    }

    /** #117 PR3 review: a due time with seconds, typed as drawn to the minute, stays, and its reminders with it. */
    @Test
    fun `saving a due time left as drawn queues nothing and closes the typing`() {
        pull(item(OTHER, "제출", "task", """{"progress":"planned","reminders":["2026-03-05T00:00:00.000Z"]}""", "\"2026-03-05T14:59:59.999Z\""))
        val shown = view(OTHER)
        model.editor.startDue(shown)
        model.editor.saveDue(shown)
        assertEquals(emptyList<Patch>(), sentPatches())
        assertEquals(null, model.editor.due.value)

        show(OTHER)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_due_move)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<Patch>(), sentPatches())
    }

    /**
     * #117 PR3 re-review: another device's due time pulled while the user types is not taken in. The save goes out over
     * what was drawn, so the Hub answers a real change with a conflict instead of undoing the other device's edit.
     */
    @Test
    fun `a due time another device moved while it was typed is neither saved over nor taken as the drawn one`() {
        val drawn = view(TASK)
        model.editor.startDue(drawn)
        pull(item(TASK, "보고서", "task", """{"progress":"planned","reminders":["2026-03-08T00:00:00.000Z"]}""", "\"2026-03-07T01:00:00.000Z\""))
        val now = runBlocking {
            withTimeout(TIMEOUT) { model.items.filterNotNull().first { items -> items.any { it.id == TASK && it.row["due_at"] == JsonPrimitive("2026-03-07T01:00:00.000Z") } } }
        }.first { it.id == TASK }

        model.editor.saveDue(now)
        assertEquals(emptyList<Patch>(), sentPatches())

        model.editor.startDue(drawn)
        pull(item(TASK, "보고서", "task", """{"progress":"planned","reminders":["2026-03-08T00:00:00.000Z"]}""", "\"2026-03-07T01:00:00.000Z\""))
        model.editor.typeDue("2026-03-05", "12:00")
        model.editor.saveDue(now)

        assertEquals(
            mapOf(
                DUE to SetEntry(Seen.Value(JsonPrimitive("2026-03-05T01:00:00.000Z")), JsonPrimitive("2026-03-05T03:00:00.000Z")),
                REMINDERS to SetEntry(Seen.Value(json(HELD)), json("""["2026-03-05T02:00:00.000Z","2026-03-04T14:00:00.000Z"]""")),
            ),
            sentPatches().single().set,
        )
    }

    /**
     * #117 PR3 re-review 3: the Item's dates change in one form at a time, as the Hub's Item form is one. A reminder
     * edited beside an open due time would leave the save moving the array drawn before it, a conflict with this
     * device's own write.
     */
    @Test
    fun `while the due time is typed its reminders take no edit, and they do again once it is closed`() {
        val drawn = view(TASK)
        model.editor.startDue(drawn)

        model.editor.removeReminder(drawn, Instant.parse("2026-03-04T12:00:00Z"))
        model.editor.typeReminder(TASK, "2026-03-05", "08:00")
        model.editor.addReminder(drawn)

        assertEquals(emptyList<Patch>(), sentPatches())
        assertEquals(ItemEditor.Refused(TASK, ItemEdits.Refusal.DUE_OPEN), model.editor.refusal.value)

        model.editor.cancelDue()
        model.editor.removeReminder(drawn, Instant.parse("2026-03-04T12:00:00Z"))
        assertEquals(SetEntry(Seen.Value(json(HELD)), json("""["2026-03-05T00:00:00.000Z"]""")), sentPatches().single().set[REMINDERS])
    }

    @Test
    fun `the screen draws no reminder edit while the due time is typed, and draws it again after cancel`() {
        show(TASK)
        val remove = context.getString(R.string.item_reminder_remove, "2026-03-04 21:00")
        compose.onNodeWithContentDescription(remove).assertExists()

        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()

        compose.onNodeWithContentDescription(remove).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_reminder_add)).assertDoesNotExist()
        compose.onNodeWithTag(ITEM_REMINDER_DATE).assertDoesNotExist()

        compose.onNodeWithText(text(R.string.item_cancel)).performScrollTo().performClick()

        compose.onNodeWithContentDescription(remove).assertExists()
        compose.onNodeWithText(text(R.string.item_reminder_add)).assertExists()
    }

    /** As at ff4cc4f8: a reminder removed first, then the due time moved, moves the array as edited, over it. */
    @Test
    fun `a reminder removed before the due time is typed moves with it as edited`() {
        show(TASK)
        compose.onNodeWithContentDescription(context.getString(R.string.item_reminder_remove, "2026-03-04 21:00")).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText("2026-03-04 21:00").fetchSemanticsNodes().isEmpty() }

        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()
        type(ITEM_DUE_TIME, "12:00")
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 2 }
        assertEquals(
            mapOf(
                DUE to SetEntry(Seen.Value(JsonPrimitive("2026-03-05T01:00:00.000Z")), JsonPrimitive("2026-03-05T03:00:00.000Z")),
                REMINDERS to SetEntry(Seen.Value(json("""["2026-03-05T00:00:00.000Z"]""")), json("""["2026-03-05T02:00:00.000Z"]""")),
            ),
            sentPatches().last().set,
        )
    }

    @Test
    fun `a due time typed outside the years the contract writes is refused on the screen and never written`() {
        show(TASK)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()

        type(ITEM_DUE_DATE, "0001-01-01")
        type(ITEM_DUE_TIME, "08:00")
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_refused_out_of_years)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<Patch>(), sentPatches())
    }

    /** One reminder without its milliseconds does not read in this build. The owner writes none: it is of a database made otherwise. */
    @Test
    fun `reminders this build cannot read are said to be there and are not edited`() {
        pull(item(OTHER, "읽기", "task", """{"progress":"planned","reminders":["2026-03-05T00:00:00Z","2026-03-06T00:00:00.000Z"]}""", "\"2026-03-05T01:00:00.000Z\""))
        show(OTHER)

        compose.onNodeWithText("2026-03-06 09:00").assertExists()
        compose.onNodeWithText(text(R.string.item_reminders_unread)).assertExists()
        compose.onNodeWithContentDescription(context.getString(R.string.item_reminder_remove, "2026-03-06 09:00")).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_reminder_add)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()
        compose.onNodeWithTag(ITEM_DUE_MOVE_REMINDERS).assertDoesNotExist()
    }

    /** moved/two_reminders_the_move_makes_one_keep_the_first, on the screen. */
    @Test
    fun `a move that puts two reminders at one moment says it keeps them as one`() {
        val held = """["1987-10-10T16:30:00.000Z","1987-10-01T00:00:00.000Z","1987-10-10T17:30:00.000Z"]"""
        pull(item(EXAM, "중간고사", "exam", """{"course_id":"$COURSE","reminders":$held}""", """{"date":"2026-03-03","tz":"Asia/Seoul"}""", allDay = true))
        show(EXAM)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()

        type(ITEM_DUE_DATE, "2026-03-04")

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_due_merged)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.item_due_not_moved)).assertDoesNotExist()
    }

    /** moved/a_move_past_the_last_year, on the screen. */
    @Test
    fun `a move that would take a reminder past the last year says the reminders stay`() {
        val held = """["2025-12-30T00:00:00.000Z","2027-01-02T00:00:00.000Z"]"""
        pull(item(EXAM, "중간고사", "exam", """{"course_id":"$COURSE","reminders":$held}""", """{"date":"2026-01-01","tz":"Asia/Seoul"}""", allDay = true))
        show(EXAM)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()

        type(ITEM_DUE_DATE, "9998-12-31")

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_due_not_moved)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.item_due_merged)).assertDoesNotExist()
    }

    @Test
    fun `the Item screen warns of the reminders that ring after its due time`() {
        pull(item(OTHER, "읽기", "task", """{"progress":"planned","reminders":["2026-03-05T02:00:00.000Z","2026-03-05T00:00:00.000Z"]}""", "\"2026-03-05T01:00:00.000Z\""))
        show(OTHER)

        compose.onNodeWithText(context.getString(R.string.item_late, "2026-03-05 11:00")).assertExists()
    }

    /** A note has no due time and no reminders (DOMAIN-MODEL): its screen offers neither, nor a progress. */
    @Test
    fun `a note's screen offers no due time, reminder or progress edit`() {
        pull(item(NOTE, "회의 메모", "note", "{}", ""))
        show(NOTE)

        compose.onNodeWithText("회의 메모").assertExists()
        compose.onNodeWithText(text(R.string.item_due_move)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_reminder_add)).assertDoesNotExist()
        compose.onNodeWithTag(ITEM_REMINDER_DATE).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_progress_none)).assertDoesNotExist()
        assertEquals(emptyList<Patch>(), sentPatches())
    }

    /**
     * #117 PR4 first task 1: an edit pressed again before the first is drawn (one DB round trip) goes over the first,
     * this device's own write, and not over the value both were pressed on, which would be a conflict of its own.
     */
    @Test
    fun `a progress pressed twice on one drawing goes the second time over the first`() {
        val drawn = view(TASK)

        model.editor.setProgress(drawn, Progress.IN_PROGRESS)
        model.editor.setProgress(drawn, Progress.BLOCKED)

        assertEquals(
            listOf(
                SetEntry(Seen.Value(JsonPrimitive("planned")), JsonPrimitive("in_progress")),
                SetEntry(Seen.Value(JsonPrimitive("in_progress")), JsonPrimitive("blocked")),
            ),
            sentPatches().map { it.set.getValue(PROGRESS) },
        )
    }

    @Test
    fun `reminders removed twice on one drawing go the second time over the first removal`() {
        val drawn = view(TASK)

        model.editor.removeReminder(drawn, Instant.parse("2026-03-04T12:00:00Z"))
        model.editor.removeReminder(drawn, Instant.parse("2026-03-05T00:00:00Z"))

        val sent = sentPatches().map { it.set.getValue(REMINDERS) }
        assertEquals(2, sent.size)
        assertEquals(Seen.Value(json(HELD)), sent[0].seen)
        assertEquals(SetEntry(Seen.Value(json("""["2026-03-05T00:00:00.000Z"]""")), sent[1].to), sent[1])
    }

    @Test
    fun `a due time saved twice on one drawing goes the second time over the first save, its reminders too`() {
        val drawn = view(TASK)
        model.editor.startDue(drawn)
        model.editor.typeDue("2026-03-05", "11:00")
        model.editor.saveDue(drawn)

        // Typing starts at what the screen draws (#239), where the iPad's starts at the first save: that is not drawn yet.
        model.editor.startDue(drawn)
        assertEquals("10:00", model.editor.due.value?.time)
        model.editor.typeDue("2026-03-05", "12:00")
        model.editor.saveDue(drawn)

        val second = sentPatches().last().set
        assertEquals(SetEntry(Seen.Value(JsonPrimitive("2026-03-05T02:00:00.000Z")), JsonPrimitive("2026-03-05T03:00:00.000Z")), second[DUE])
        assertEquals(
            SetEntry(Seen.Value(json("""["2026-03-05T01:00:00.000Z","2026-03-04T13:00:00.000Z"]""")), json("""["2026-03-05T02:00:00.000Z","2026-03-04T14:00:00.000Z"]""")),
            second[REMINDERS],
        )
    }

    /** What the fields show is what is saved, though it is the due time still drawn. */
    @Test
    fun `a due time put back before its save is drawn is stored`() {
        val drawn = view(TASK)
        model.editor.startDue(drawn)
        model.editor.typeDue("2026-03-05", "11:00")
        model.editor.saveDue(drawn)
        model.editor.startDue(drawn)
        model.editor.typeDue("2026-03-05", "10:00")
        model.editor.saveDue(drawn)

        assertEquals(JsonPrimitive("2026-03-05T01:00:00.000Z"), sentPatches().last().set.getValue(DUE).to)
    }

    /**
     * Fix 1 row 6 (U1): a press on a new drawing that still shows what the first write went over, before that write is
     * stored, goes over the first: no drawing can hold it yet. The store is held, as a busy IO thread holds it.
     */
    @Test
    fun `a press before the first write is stored goes over it, though drawn anew with the value it went over`() {
        val held = Held()
        val editor = ItemEditor(UserData(store.db), InOrder(store.scope(held)))
        val drawn = view(TASK)

        editor.setProgress(drawn, Progress.IN_PROGRESS)
        editor.setProgress(drawn.copy(), Progress.BLOCKED)
        held.release()

        assertEquals(
            listOf(
                SetEntry(Seen.Value(JsonPrimitive("planned")), JsonPrimitive("in_progress")),
                SetEntry(Seen.Value(JsonPrimitive("in_progress")), JsonPrimitive("blocked")),
            ),
            sentPatches().map { it.set.getValue(PROGRESS) },
        )
    }

    /**
     * #205 decision 4: an edit the store fails, as on a full disk, is no crash: the value stays as drawn, the screen
     * says so, and the next press goes over the value shown, not over the one never stored.
     */
    @Test
    fun `a progress the store fails is not taken and says so, and the next one goes over the progress shown`() {
        show(TASK)
        store.fillDisk()

        compose.onNodeWithText(text(R.string.progress_in_progress)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_failed)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
        assertEquals(emptyList<Patch>(), sentPatches())
        assertEquals(JsonPrimitive("planned"), ItemEdits.valueOf(view(TASK).row, PROGRESS))

        store.freeDisk()
        compose.onNodeWithText(text(R.string.progress_blocked)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(SetEntry(Seen.Value(JsonPrimitive("planned")), JsonPrimitive("blocked")), sentPatches().single().set.getValue(PROGRESS))
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_failed)).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun `a reminder the store fails is not taken and says so, keeps what was typed, and the next press stores it`() {
        show(TASK)
        store.fillDisk()

        type(ITEM_REMINDER_DATE, "2026-03-05")
        type(ITEM_REMINDER_TIME, "08:00")
        compose.onNodeWithText(text(R.string.item_reminder_add)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_failed)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
        assertEquals(emptyList<Patch>(), sentPatches())
        assertEquals(json(HELD), ItemEdits.valueOf(view(TASK).row, REMINDERS))
        assertEquals(ItemEditor.ReminderDraft(TASK, "2026-03-05", "08:00"), model.editor.reminder.value)
        compose.onNodeWithText("2026-03-05").assertExists()

        store.freeDisk()
        compose.onNodeWithText(text(R.string.item_reminder_add)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        val added = """["2026-03-05T00:00:00.000Z","2026-03-04T12:00:00.000Z","2026-03-04T23:00:00.000Z"]"""
        assertEquals(mapOf(REMINDERS to SetEntry(Seen.Value(json(HELD)), json(added))), sentPatches().single().set)
        assertNull(model.editor.reminder.value)
    }

    @Test
    fun `a due time the store fails is not taken and says so, keeps what was typed, and the next press stores it`() {
        show(TASK)
        store.fillDisk()

        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()
        type(ITEM_DUE_TIME, "12:00")
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_failed)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
        assertEquals(emptyList<Patch>(), sentPatches())
        assertEquals(JsonPrimitive("2026-03-05T01:00:00.000Z"), ItemEdits.valueOf(view(TASK).row, DUE))
        assertEquals("12:00", model.editor.due.value?.time)
        assertEquals(false, model.editor.due.value?.saving)
        compose.onNodeWithTag(ITEM_DUE_TIME).assertIsEnabled()

        store.freeDisk()
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(
            SetEntry(Seen.Value(JsonPrimitive("2026-03-05T01:00:00.000Z")), JsonPrimitive("2026-03-05T03:00:00.000Z")),
            sentPatches().single().set.getValue(DUE),
        )
        assertNull(model.editor.due.value)
    }

    /**
     * #205 Fix 2: a due time being stored is locked, as the create form being stored is (decision 2): what is stored is what
     * was typed as it was pressed.
     */
    @Test
    fun `a due time being stored takes no typing and no second save, and closes once it is stored`() {
        val held = Held()
        val scope = CoroutineScope(SupervisorJob() + held)
        try {
            val editor = ItemEditor(UserData(store.db), InOrder(scope))
            val drawn = view(TASK)
            editor.startDue(drawn)
            editor.typeDue("2026-03-05", "12:00")
            editor.saveDue(drawn)

            editor.typeDue("2026-03-05", "13:00")
            editor.moveRemindersWithDue(false)
            editor.saveDue(drawn)

            assertEquals("12:00", editor.due.value?.time)
            assertEquals(true, editor.due.value?.moveReminders)
            assertEquals(emptyList<Patch>(), sentPatches())
            held.runAll()
            assertEquals(listOf(JsonPrimitive("2026-03-05T03:00:00.000Z")), sentPatches().map { it.set.getValue(DUE).to })
            assertNull(editor.due.value)
        } finally {
            scope.cancel()
        }
    }

    /** #205 Fix 2 on the screen: while its save is stored the due time's fields and save are off, and its cancel is not (decision 3). */
    @Test
    fun `while a due time is being stored its fields and save are off, its cancel still closes it, and the save still ends`() {
        val held = Held()
        val scope = CoroutineScope(SupervisorJob() + held)
        try {
            val live = AgendaModel(UserData(store.db), clock, scope)
            live.open(TASK)
            compose.setContent { AgendaScreen(ONE_PANE, live) }
            compose.waitUntil(TIMEOUT) {
                held.runAll()
                compose.onAllNodesWithText(text(R.string.item_due_move)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()
            type(ITEM_DUE_TIME, "12:00")
            compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()
            compose.waitForIdle()

            for (tag in listOf(ITEM_DUE_DATE, ITEM_DUE_TIME, ITEM_DUE_MOVE_REMINDERS)) compose.onNodeWithTag(tag).assertIsNotEnabled()
            compose.onNodeWithText(text(R.string.item_save)).assertIsNotEnabled()
            compose.onNodeWithText(text(R.string.item_cancel)).assertIsEnabled().performClick()
            assertNull(live.editor.due.value)

            held.runAll()
            assertEquals(listOf(JsonPrimitive("2026-03-05T03:00:00.000Z")), sentPatches().map { it.set.getValue(DUE).to })
        } finally {
            scope.cancel()
        }
    }

    /** #205 decision 4 on the 할 일 tab itself, not on AgendaRows alone: a check the store fails says so above the list. */
    @Test
    fun `the 할 일 tab shows a check the store failed above its list`() {
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        val check = context.getString(R.string.agenda_check_named, "보고서")
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(check).fetchSemanticsNodes().isNotEmpty() }
        store.fillDisk()

        compose.onNodeWithContentDescription(check).performClick()

        val line = context.getString(R.string.item_lost, "보고서")
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
        assertEquals(emptyList<Patch>(), sentPatches())
    }

    /**
     * #205 decision 1 on the 할 일 tab itself: a create form's save the store failed after the form closed shows above
     * the list, and 닫기 there ends it. The store is held, as a busy IO thread holds it, so the form closes first.
     */
    @Test
    fun `the 할 일 tab shows a save lost after its form closed, and 닫기 there ends it`() {
        store.fillDisk()
        val held = Held()
        val scope = CoroutineScope(SupervisorJob() + held)
        try {
            val live = AgendaModel(UserData(store.db), clock, scope)
            live.creator.start()
            live.creator.type { it.copy(title = "새 일") }
            live.creator.save()
            live.creator.cancel()
            compose.setContent { AgendaScreen(ONE_PANE, live) }
            val line = context.getString(R.string.create_lost, "새 일", 1)

            compose.waitUntil(TIMEOUT) {
                held.runAll()
                compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(text(R.string.create_lost_dismiss)).performClick()

            assertNull(live.creator.lost.value)
            compose.waitUntil(TIMEOUT) {
                held.runAll()
                compose.onAllNodesWithText(line).fetchSemanticsNodes().isEmpty()
            }
        } finally {
            scope.cancel()
        }
    }

    /** Fix 1 row 2: "24:00" is no time; a lenient read took it for 00:00 of the same day, a day early. */
    @Test
    fun `a due time or a reminder typed for 24 00 is refused on the Item screen and never written`() {
        val drawn = view(TASK)
        model.editor.startDue(drawn)
        model.editor.typeDue("2026-03-05", "24:00")
        model.editor.saveDue(drawn)
        assertEquals(ItemEdits.Refusal.NOT_A_TIME, model.editor.refusal.value?.why)
        model.editor.cancelDue()

        model.editor.typeReminder(TASK, "2026-03-05", "24:00")
        model.editor.addReminder(drawn)
        assertEquals(ItemEdits.Refusal.NOT_A_TIME, model.editor.refusal.value?.why)
        assertEquals(emptyList<Patch>(), sentPatches())

        model.editor.startDue(drawn)
        model.editor.typeDue("2026-03-05", "23:59")
        model.editor.saveDue(drawn)
        assertEquals(JsonPrimitive("2026-03-05T14:59:00.000Z"), sentPatches().single().set.getValue(DUE).to)
    }

    /** Back keeps what is typed (D55), and what was refused ends with the screen. */
    @Test
    fun `the due time and reminder typed on an Item are there as it opens again after back`() {
        model.open(TASK)
        type(view(TASK))

        model.close()

        assertEquals(null, model.editor.refusal.value)
        model.open(TASK)
        assertEquals("11:00" to "08:00", model.editor.run { due.value?.time to reminder.value?.time })
        model.editor.cancelDue()
        model.close()
        assertEquals("cancelled", null, model.editor.due.value)
        model.open(TASK)
        model.editor.startDue(view(TASK))
        model.close()
        assertEquals("nothing typed", null, model.editor.due.value)
        model.editor.removeReminder(view(TASK), Instant.parse("2026-03-04T12:00:00Z"))
        assertEquals(1, sentPatches().size)
    }

    @Test
    fun `what was typed for an Item waits while another is open, which shows none of it`() {
        pull(item(OTHER, "발표", "task", """{"progress":"planned"}""", "\"2026-03-06T01:00:00.000Z\""))
        model.open(TASK)
        type(view(TASK))

        model.open(TASK)
        assertEquals(TASK, model.editor.due.value?.itemId)
        assertEquals(TASK, model.editor.reminder.value?.itemId)

        show(OTHER)
        assertEquals(null, model.editor.refusal.value)
        compose.onNodeWithTag(ITEM_DUE_DATE).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_edit)).performScrollTo().assertIsEnabled()

        compose.runOnIdle { model.open(TASK) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(ITEM_DUE_DATE).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.item_edit)).performScrollTo().assertIsNotEnabled()
        assertEquals("11:00" to "08:00", model.editor.run { due.value?.time to reminder.value?.time })
    }

    @Test
    fun `that the reminders stay is a choice back keeps, with the due time as it was`() {
        model.open(TASK)
        model.editor.startDue(view(TASK))
        model.editor.moveRemindersWithDue(false)

        model.close()

        assertEquals(false, model.editor.due.value?.moveReminders)
    }

    /** The write goes on, and a process that lives to end it has nothing left to type. */
    @Test
    fun `a due time being stored is not saved as typed, and one the store failed is`() {
        val held = Held()
        val scope = CoroutineScope(SupervisorJob() + held)
        try {
            val editor = ItemEditor(UserData(store.db), InOrder(scope))
            editor.startDue(view(TASK))
            editor.typeDue("2026-03-05", "12:00")
            store.fillDisk()
            editor.saveDue(view(TASK))
            assertNull(editor.saved())

            held.runAll()

            assertEquals(listOf(TASK, "2026-03-05", "12:00"), editor.saved()?.getStringArray("due")?.toList())
        } finally {
            scope.cancel()
        }
    }

    /** One limit for both, which the system keeps with all the rest of the app. */
    @Test
    fun `a due time and a reminder that fit alone and not together are saved as far as they fit`() {
        fun typed(letters: Int): List<String> {
            model.editor.startDue(view(TASK))
            model.editor.typeDue("2026-03-05", "1".repeat(letters))
            model.editor.typeReminder(TASK, "2026-03-05", "1".repeat(letters))
            return model.editor.saved()!!.keySet().sorted()
        }

        assertEquals(listOf("due", "move", "reminder"), typed(4_000))
        assertEquals(listOf("due", "move"), typed(6_000))
    }

    @Test
    fun `what was typed comes back over an Item that is here, and not over one deleted for good since`() {
        type(view(TASK))
        val saved = model.editor.saved()!!
        fun restored(): Pair<String?, String?> {
            model.editor.forget { false }
            model.editor.restore(saved)
            return model.editor.run { due.value?.itemId to reminder.value?.itemId }
        }
        assertEquals(TASK to TASK, restored())

        store.db.cache().remove("item", TASK)

        assertEquals(null to null, restored())
    }

    /** What is longer than the system keeps is left out, or the app would die as it is put away. */
    @Test
    fun `no field typed on an Item outgrows what the system keeps, which says it is too long, and the other is saved`() {
        val long = "a".repeat(600_000)
        for ((date, time) in listOf(long to "08:00", "2026-03-05" to long)) {
            model.editor.startDue(view(TASK))
            model.editor.typeDue("2026-03-05", "12:00")
            model.editor.typeReminder(TASK, date, time)
            assertEquals(listOf("due", "move"), model.editor.saved()!!.keySet().sorted())
            model.editor.cancelDue()
            model.editor.addReminder(view(TASK))
            assertEquals(ItemEdits.Refusal.TOO_LONG, model.editor.refusal.value?.why)

            model.editor.startDue(view(TASK))
            model.editor.typeDue(date, time)
            model.editor.typeReminder(TASK, "2026-03-05", "08:00")
            assertEquals(listOf("reminder"), model.editor.saved()!!.keySet().toList())
            model.editor.saveDue(view(TASK))
            assertEquals(ItemEdits.Refusal.TOO_LONG, model.editor.refusal.value?.why)
        }
        assertEquals(emptyList<Patch>(), sentPatches())
    }

    @Test
    fun `what was typed for an Item ends as it is deleted for good`() {
        type(view(TASK))
        model.editor.forget { it == TASK }
        assertEquals(TASK to TASK, model.editor.run { due.value?.itemId to reminder.value?.itemId })

        model.editor.forget { false }

        assertEquals(null to null, model.editor.run { due.value to reminder.value })
    }

    @Test
    fun `a change half typed is told of beside what opens it, and on no other Item`() {
        pull(item(OTHER, "발표", "task", """{"progress":"planned"}""", "\"2026-03-06T01:00:00.000Z\""))
        show(TASK)
        compose.onNodeWithText(text(R.string.item_edit)).performScrollTo().performClick()
        type(CREATE_TITLE, "고친 보고서")
        compose.runOnIdle { model.close() }

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.campus_edit_kept)).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { model.open(OTHER) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText("발표").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.campus_edit_kept)).assertDoesNotExist()

        compose.runOnIdle { model.close() }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(AGENDA_CREATE).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.campus_edit_kept)).assertDoesNotExist()
    }

    @Test
    fun `a new one half typed is told of under what makes one`() {
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(AGENDA_CREATE).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.campus_edit_kept)).assertDoesNotExist()
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        type(CREATE_TITLE, "새 일")
        compose.runOnIdle { model.close() }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.campus_edit_kept)).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.onNodeWithTag(CREATE_TITLE).assertTextContains("새 일")
        compose.onNodeWithText(text(R.string.item_cancel)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(AGENDA_CREATE).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(R.string.campus_edit_kept)).assertDoesNotExist()
    }

    /** Opens the due time and a reminder for typing on [drawn], and a refusal beside them. */
    private fun type(drawn: UserData.ItemView) {
        model.editor.startDue(drawn)
        model.editor.typeDue("2026-03-05", "11:00")
        model.editor.typeReminder(drawn.id, "2026-03-05", "08:00")
        model.editor.addReminder(drawn)
        assertEquals(ItemEdits.Refusal.DUE_OPEN, model.editor.refusal.value?.why)
    }

    private fun show(id: String) {
        model.open(id)
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_back)).fetchSemanticsNodes().isNotEmpty() }
        view(id)
        compose.waitForIdle()
    }

    private fun type(tag: String, value: String) {
        compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
    }

    private fun view(id: String): UserData.ItemView =
        runBlocking { withTimeout(TIMEOUT) { model.items.filterNotNull().first { items -> items.any { it.id == id } } } }.first { it.id == id }

    private fun text(id: Int): String = context.getString(id)

    private fun json(value: String): JsonElement = Json.parseToJsonElement(value)

    private fun sentPatches(): List<Patch> = store.db.applied().map { it as Patch }

    private fun item(id: String, title: String, kind: String, fields: String, due: String, allDay: Boolean = false): String {
        val day = if (allDay) ""","all_day":true""" else ""
        val dueAt = if (due.isEmpty()) "" else ""","due_at":$due"""
        return """{"id":"$id","kind":"$kind","schema_version":1,"title":"$title"$dueAt$day,"fields":$fields,"rev":1}"""
    }

    /** Has the owner hold [rows], written by another device. */
    private fun pull(vararg rows: String) = rows.forEach { store.db.hold(it) }

    @Test
    fun `an Item's title, body and date are changed on one form, and only what was typed otherwise is written, in one patch`() {
        show(TASK)
        compose.onNodeWithText(text(R.string.item_edit)).performScrollTo().performClick()
        compose.onNodeWithTag(CREATE_TITLE).assertTextContains("보고서")
        compose.onNodeWithTag(CREATE_DATE).assertTextContains("2026-03-05")
        compose.onNodeWithText(text(R.string.kind_exam)).assertDoesNotExist()
        compose.onNodeWithTag(CREATE_REPEAT).assertDoesNotExist()

        type(CREATE_TITLE, "고친 보고서")
        type(CREATE_BODY, "세 쪽")
        type(CREATE_TIME, "")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }

        assertEquals(
            mapOf(
                "title" to SetEntry(Seen.Value(JsonPrimitive("보고서")), JsonPrimitive("고친 보고서")),
                DUE to SetEntry(Seen.Value(JsonPrimitive("2026-03-05T01:00:00.000Z")), json("""{"date":"2026-03-05","tz":"Asia/Seoul"}""")),
                "all_day" to SetEntry(Seen.Value(JsonNull), JsonPrimitive(true)),
            ),
            sentPatches().single().set - "body",
        )
        assertEquals(JsonPrimitive("세 쪽"), sentPatches().single().set["body"]?.to)
        // Back on the Item, as it is now.
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText("고친 보고서").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(CREATE_TITLE).assertDoesNotExist()
        assertEquals(TASK, model.openItem.value)
    }

    @Test
    fun `the form left as it opened writes nothing and closes, and back leaves it for the Item`() {
        show(TASK)
        compose.onNodeWithText(text(R.string.item_edit)).performScrollTo().performClick()
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { model.creator.form.value == null }
        assertEquals(emptyList<Patch>(), sentPatches())

        model.creator.change(view(TASK))
        model.close()
        assertEquals(listOf(null, TASK), listOf(model.creator.form.value, model.openItem.value))
        model.close()
        assertEquals(null, model.openItem.value)
    }

    /** Another Item, or a new one, is opened beside a form half written. */
    @Test
    fun `what was typed over an Item is there when it is changed again, and not over another`() {
        pull(item(OTHER, "다른 일", "task", """{"progress":"planned"}""", ""))
        model.open(TASK)
        model.creator.change(view(TASK))
        model.creator.type { it.copy(title = "고친 보고서") }

        model.open(OTHER)
        model.creator.change(view(OTHER))
        assertEquals("다른 일", model.creator.form.value?.draft?.title)
        model.creator.start()
        assertEquals("", model.creator.form.value?.draft?.title)

        model.open(TASK)
        model.creator.change(view(TASK))
        assertEquals("고친 보고서", model.creator.form.value?.draft?.title)
    }

    @Test
    fun `a change the store fails keeps the form as typed and says so, and the next save stores it`() {
        show(TASK)
        model.creator.change(view(TASK))
        model.creator.type { it.copy(title = "고친 보고서") }
        store.fillDisk()

        model.creator.save()
        compose.waitUntil(TIMEOUT) { model.creator.form.value?.failed == true }
        assertEquals("고친 보고서", model.creator.form.value?.draft?.title)
        assertEquals(emptyList<Patch>(), sentPatches())

        store.freeDisk()
        model.creator.save()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
    }

    /** The due time typed on the Item's screen would be lost under the form, which has it too. */
    @Test
    fun `while the due time is typed the form is not opened`() {
        show(TASK)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()

        compose.onNodeWithText(text(R.string.item_edit)).assertIsNotEnabled()
    }

    @Test
    fun `an event has its start and end on the form, and no due time to move on its screen`() {
        pull("""{"id":"$EXAM","kind":"event","schema_version":1,"title":"세미나","starts_at":"2026-03-05T01:00:00.000Z","fields":{},"rev":1}""")
        show(EXAM)
        compose.onNodeWithText(text(R.string.item_due_move)).assertDoesNotExist()

        compose.onNodeWithText(text(R.string.item_edit)).performScrollTo().performClick()
        type(CREATE_END, "11:00")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }

        assertEquals(mapOf("ends_at" to SetEntry(Seen.Value(JsonNull), JsonPrimitive("2026-03-05T02:00:00.000Z"))), sentPatches().single().set)
    }

    private companion object {
        const val COURSE = "00000000-0000-4000-8000-000000000099"
        const val OF_COURSE = """{"course_id":"$COURSE"}"""
        const val PROGRESS = "fields.progress"
        const val REMINDERS = "fields.reminders"
        const val DUE = "due_at"
        const val HELD = """["2026-03-05T00:00:00.000Z","2026-03-04T12:00:00.000Z"]"""
        const val TASK = "00000000-0000-4000-8000-0000000000a1"
        const val OTHER = "00000000-0000-4000-8000-0000000000a3"
        const val ASSIGNMENT = "00000000-0000-4000-8000-0000000000b1"
        const val EXAM = "00000000-0000-4000-8000-0000000000c1"
        const val NOTE = "00000000-0000-4000-8000-0000000000d1"
        const val TIMEOUT = 10_000L
    }
}
