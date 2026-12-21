package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.HubCopies
import campuslife.android.data.SyncMeta
import campuslife.android.data.SyncStore
import campuslife.android.data.UserData
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.EntityName
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.Progress
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import campuslife.wire.wireJson
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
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
    private lateinit var sync: SyncStore
    private lateinit var model: AgendaModel
    private var rev = 0L

    @Before
    fun open() {
        store = ModelStore(
            Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path).allowMainThreadQueries().build(),
        )
        sync = SyncStore(store.db, BlobFiles(File(folder.root, "blobs")), clock, HubCopies(folder.newFolder(), clock))
        store.db.syncMeta().put(SyncMeta(hubId = HUB, epoch = EPOCH, cursor = 0))
        model = AgendaModel(UserData(store.db), clock, store.scope())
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
        pull(item(ASSIGNMENT, "과제", "assignment", "{}", "\"2026-03-05T01:00:00.000Z\""))
        show(ASSIGNMENT)

        compose.onNodeWithText(text(R.string.progress_blocked)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonNull), JsonPrimitive("blocked"))), sentPatches().single().set)

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.agenda_pending)).fetchSemanticsNodes().isNotEmpty() }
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
    fun `a reminder the Item has, or one that is no time, is refused on the screen and never queued`() {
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
    fun `an all-day due date is typed as a date in its own zone, and the shape is the Hub's to change`() {
        pull(item(EXAM, "중간고사", "exam", "{}", """{"date":"2026-03-05","tz":"America/New_York"}""", allDay = true))
        show(EXAM)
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
    fun `a due time typed outside the years the contract writes is refused on the screen and never queued`() {
        show(TASK)
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()

        type(ITEM_DUE_DATE, "0001-01-01")
        type(ITEM_DUE_TIME, "08:00")
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.item_refused_out_of_years)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<Patch>(), sentPatches())
    }

    /** One reminder without its milliseconds does not read in this build: the array is the Hub's to edit, the due time is not. */
    @Test
    fun `reminders this build cannot read are edited on the Hub, and the due time still moves alone`() {
        pull(item(OTHER, "읽기", "task", """{"progress":"planned","reminders":["2026-03-05T00:00:00Z","2026-03-06T00:00:00.000Z"]}""", "\"2026-03-05T01:00:00.000Z\""))
        show(OTHER)

        compose.onNodeWithText("2026-03-06 09:00").assertExists()
        compose.onNodeWithText(text(R.string.item_reminders_on_hub)).assertExists()
        compose.onNodeWithContentDescription(context.getString(R.string.item_reminder_remove, "2026-03-06 09:00")).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_reminder_add)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.item_due_move)).performScrollTo().performClick()
        compose.onNodeWithTag(ITEM_DUE_MOVE_REMINDERS).assertDoesNotExist()
        type(ITEM_DUE_TIME, "12:00")
        compose.onNodeWithText(text(R.string.item_save)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(
            mapOf(DUE to SetEntry(Seen.Value(JsonPrimitive("2026-03-05T01:00:00.000Z")), JsonPrimitive("2026-03-05T03:00:00.000Z"))),
            sentPatches().single().set,
        )
    }

    /** moved/two_reminders_the_move_makes_one_keep_the_first, on the screen. */
    @Test
    fun `a move that puts two reminders at one moment says it keeps them as one`() {
        val held = """["1987-10-10T16:30:00.000Z","1987-10-01T00:00:00.000Z","1987-10-10T17:30:00.000Z"]"""
        pull(item(EXAM, "중간고사", "exam", """{"reminders":$held}""", """{"date":"2026-03-03","tz":"Asia/Seoul"}""", allDay = true))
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
        pull(item(EXAM, "중간고사", "exam", """{"reminders":$held}""", """{"date":"2026-01-01","tz":"Asia/Seoul"}""", allDay = true))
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

    private fun show(id: String) {
        model.open(id)
        compose.setContent { AgendaScreen(model) }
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

    private fun sentPatches(): List<Patch> = sync.nextBatch().map { wireJson.decodeFromString(MutationSerializer, it.body) as Patch }

    private fun item(id: String, title: String, kind: String, fields: String, due: String, allDay: Boolean = false): Change {
        rev += 1
        val day = if (allDay) ""","all_day":true""" else ""
        val dueAt = if (due.isEmpty()) "" else ""","due_at":$due"""
        val row = Json.parseToJsonElement(
            """{"id":"$id","kind":"$kind","schema_version":1,"title":"$title"$dueAt$day,"fields":$fields,"rev":$rev}""",
        ) as JsonObject
        return Change(EntityName.ITEM, id, rev, false, row)
    }

    private fun pull(vararg changes: Change) {
        sync.beginPull()
        sync.applyPage(ChangesPage(hubId = HUB, epoch = EPOCH, changes = changes.toList(), nextSince = rev, hasMore = false))
    }

    private companion object {
        const val HUB = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val EPOCH = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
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
