package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.agenda.ItemCreate
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.hold
import campuslife.wire.CreateItem
import campuslife.wire.DateValue
import campuslife.wire.ItemKind
import campuslife.wire.Patch
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The "할 일" tab's create form over the real tab model (#117 decision 7): what a save queues, and what it refuses. */
@RunWith(AndroidJUnit4::class)
class ItemCreateScreenTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Wednesday 2026-03-04 10:00 in Seoul. */
    private val clock = Clock.fixed(Instant.parse("2026-03-04T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var store: ModelStore
    private lateinit var model: AgendaModel
    private var writes = 0

    @Before
    fun open() {
        store = ModelStore(
            Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path).allowMainThreadQueries().build(),
        )
        model = AgendaModel(UserData(store.db) { writes += 1 }, clock, store.scope())
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(AGENDA_CREATE).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.waitForIdle()
    }

    @After
    fun close() = store.close()

    @Test
    fun `the form makes what has a time, and no other kind`() {
        for (kind in listOf(R.string.kind_task, R.string.kind_assignment, R.string.kind_exam, R.string.kind_event)) {
            compose.onNodeWithText(text(kind)).assertExists()
        }
        for (other in listOf(R.string.kind_note, R.string.kind_lecture_session, R.string.kind_course)) {
            compose.onNodeWithText(text(other)).assertDoesNotExist()
        }
    }

    @Test
    fun `an assignment is made for the course chosen, with its body, and not without a course`() {
        store.db.hold("""{"id":"$COURSE","kind":"course","schema_version":1,"title":"자료구조","fields":{},"rev":1}""")
        compose.onNodeWithText(text(R.string.kind_assignment)).performClick()
        compose.onNodeWithTag(CREATE_REPEAT).assertDoesNotExist()
        type(CREATE_TITLE, "보고서")
        type(CREATE_BODY, "세 쪽 이내")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.create_refused_no_course)).assertExists()

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText("자료구조").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("자료구조").performScrollTo().performClick()
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentCreates().size == 1 }

        val made = sentCreates().single().data
        assertEquals(listOf(ItemKind.ASSIGNMENT, "보고서", "세 쪽 이내"), listOf(made.kind, made.title, made.body))
        assertEquals(Json.parseToJsonElement("""{"course_id":"$COURSE"}"""), made.fields)
    }

    @Test
    fun `with no course to choose, an exam's form says where one is made`() {
        compose.onNodeWithText(text(R.string.kind_exam)).performClick()

        compose.onNodeWithText(text(R.string.create_no_course)).assertExists()
    }

    /** The repeat of a task is hidden as the form turns to an assignment, and holds nothing of it back. */
    @Test
    fun `a repeat chosen for a task and left as the form turns to an assignment takes no reminder from it`() {
        model.creator.type { it.copy(repeat = true, kind = ItemKind.ASSIGNMENT) }
        model.creator.typeReminder("2026-03-05", "08:00")
        model.creator.addReminder()

        assertEquals(listOf(Instant.parse("2026-03-04T23:00:00Z")), model.creator.form.value?.draft?.reminders)
    }

    @Test
    fun `a task made on the form is planned, with its due time and reminder, in one create, and the form closes`() {
        type(CREATE_TITLE, "보고서")
        type(CREATE_DATE, "2026-03-05")
        type(CREATE_TIME, "10:00")
        type(CREATE_REMINDER_DATE, "2026-03-05")
        type(CREATE_REMINDER_TIME, "08:00")
        compose.onNodeWithText(text(R.string.item_reminder_add)).performScrollTo().performClick()
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentCreates().size == 1 }

        val create = sentCreates().single()
        assertEquals(ItemKind.TASK, create.data.kind)
        assertEquals("보고서", create.data.title)
        assertEquals(DateValue.At(Instant.parse("2026-03-05T01:00:00Z")), create.data.dueAt)
        assertEquals(Json.parseToJsonElement("""{"progress":"planned","reminders":["2026-03-04T23:00:00.000Z"]}"""), create.data.fields)
        assertEquals(1, writes)
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(CREATE_SCREEN).fetchSemanticsNodes().isEmpty() }
        assertEquals(null, model.creator.form.value)
    }

    @Test
    fun `a weekly event made on the form queues one create a day in one transaction, with no reminder`() {
        compose.onNodeWithText(text(R.string.kind_event)).performClick()
        type(CREATE_TITLE, "동아리")
        compose.onNodeWithTag(CREATE_REPEAT).performScrollTo().performClick()
        compose.onNodeWithText("월").performScrollTo().performClick()
        compose.onNodeWithText("수").performScrollTo().performClick()
        type(CREATE_REPEAT_START, "18:00")
        type(CREATE_REPEAT_END, "20:00")
        type(CREATE_REPEAT_FROM, "2026-03-02")
        type(CREATE_REPEAT_UNTIL, "2026-03-11")
        compose.onNodeWithText(text(R.string.item_reminder_add)).assertDoesNotExist()
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentCreates().size == 4 }

        val creates = sentCreates()
        assertEquals(1, writes)
        assertEquals(
            listOf("2026-03-02", "2026-03-04", "2026-03-09", "2026-03-11").map { day ->
                DateValue.At(Instant.parse("${day}T09:00:00Z")) to DateValue.At(Instant.parse("${day}T11:00:00Z"))
            },
            creates.map { it.data.startsAt to it.data.endsAt },
        )
        assertEquals(List(4) { ItemKind.EVENT }, creates.map { it.data.kind })
        assertEquals(List(4) { Json.parseToJsonElement("{}") }, creates.map { it.data.fields })
        assertEquals(4, creates.map { it.id }.toSet().size)
    }

    @Test
    fun `a repeat of 201 days is refused on the form and queues nothing, and one of 200 is made`() {
        type(CREATE_TITLE, "운동")
        compose.onNodeWithTag(CREATE_REPEAT).performScrollTo().performClick()
        for (day in listOf("월", "화", "수", "목", "금", "토", "일")) compose.onNodeWithText(day).performScrollTo().performClick()
        type(CREATE_REPEAT_START, "07:00")
        type(CREATE_REPEAT_END, "08:00")
        type(CREATE_REPEAT_FROM, "2026-01-01")
        type(CREATE_REPEAT_UNTIL, "2026-07-20")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()

        compose.onNodeWithText(text(R.string.create_refused_too_many)).assertExists()
        assertEquals(emptyList<CreateItem>(), sentCreates())
        assertEquals(0, writes)

        type(CREATE_REPEAT_UNTIL, "2026-07-19")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentCreates().size == 200 }
        assertEquals(1, writes)
    }

    /** Fix 1 row 3: a reminder left from the single form is hidden while the form repeats, so it does not stop the save. */
    @Test
    fun `a repeat takes no reminder typed on it, and one left from the single form neither goes out nor stops the save`() {
        model.creator.type { it.copy(title = "스터디") }
        model.creator.typeReminder("2026-03-05", "08:00")
        model.creator.addReminder()
        model.creator.type { it.copy(repeat = true, weekdays = setOf(1), start = "09:00", end = "10:00", from = "2026-03-02", until = "2026-03-30") }

        model.creator.typeReminder("2026-03-06", "08:00")
        model.creator.addReminder()
        assertEquals(ItemCreate.Refusal.REMINDERS_ON_REPEAT, model.creator.form.value?.refusal)
        assertEquals(1, model.creator.form.value?.draft?.reminders?.size)

        assertEquals(true, model.creator.save())
        compose.waitUntil(TIMEOUT) { sentCreates().size == 5 }
        assertEquals(List(5) { Json.parseToJsonElement("""{"progress":"planned"}""") }, sentCreates().map { it.data.fields })
    }

    @Test
    fun `an end time typed for an event and left as the form turns to a task does not stop the task's save`() {
        compose.onNodeWithText(text(R.string.kind_event)).performClick()
        type(CREATE_END, "11:00")
        compose.onNodeWithText(text(R.string.kind_task)).performClick()
        compose.onNodeWithTag(CREATE_END).assertDoesNotExist()
        type(CREATE_TITLE, "보고서")
        type(CREATE_DATE, "2026-03-05")
        type(CREATE_TIME, "10:00")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentCreates().size == 1 }

        assertEquals(null, sentCreates().single().data.endsAt)
        assertEquals(DateValue.At(Instant.parse("2026-03-05T01:00:00Z")), sentCreates().single().data.dueAt)
    }

    @Test
    fun `an event typed across midnight on the form ends on the day typed for its end`() {
        compose.onNodeWithText(text(R.string.kind_event)).performClick()
        type(CREATE_TITLE, "관측회")
        type(CREATE_DATE, "2026-03-05")
        type(CREATE_TIME, "23:00")
        type(CREATE_END_DATE, "2026-03-06")
        type(CREATE_END, "01:00")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sentCreates().size == 1 }

        val made = sentCreates().single().data
        assertEquals(DateValue.At(Instant.parse("2026-03-05T14:00:00Z")) to DateValue.At(Instant.parse("2026-03-05T16:00:00Z")), made.startsAt to made.endsAt)
    }

    @Test
    fun `a reminder typed for 24 00 is no time on the form`() {
        type(CREATE_REMINDER_DATE, "2026-03-05")
        type(CREATE_REMINDER_TIME, "24:00")
        compose.onNodeWithText(text(R.string.item_reminder_add)).performScrollTo().performClick()

        assertEquals(ItemCreate.Refusal.NOT_A_TIME, model.creator.form.value?.refusal)
        assertEquals(emptyList<Instant>(), model.creator.form.value?.draft?.reminders)
    }

    /** As "마감 바꾸기" of the same Item does (D55). */
    @Test
    fun `a due time moved on the form says where the reminders go, or which ring too late`() {
        change("assignment", """"due_at":"2026-03-05T10:00:00.000Z","fields":{"course_id":"$COURSE","reminders":["2026-03-04T23:00:00.000Z"]}""")
        compose.onNodeWithTag(ITEM_DUE_MOVE_REMINDERS).assertIsOn()
        type(CREATE_DATE, "2026-03-03")

        compose.onNodeWithText(context.getString(R.string.item_due_moved, "2026-03-03 08:00")).assertExists()
        compose.onNodeWithTag(ITEM_DUE_MOVE_REMINDERS).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.item_due_late, "2026-03-05 08:00")).assertExists()
        compose.onNodeWithTag(ITEM_DUE_MOVE_REMINDERS).performScrollTo().performClick()
        type(CREATE_TIME, "")
        compose.onNodeWithText(text(R.string.item_due_reshaped)).assertExists()
        type(CREATE_TIME, "19:00")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { store.db.applied().isNotEmpty() }
        assertEquals(setOf("due_at", "fields.reminders"), (store.db.applied().single() as Patch).set.keys)
    }

    @Test
    fun `a start moved on the form says where the reminders go, or which ring too late`() {
        change("exam", """"starts_at":"2026-03-05T10:00:00.000Z","ends_at":"2026-03-05T11:00:00.000Z","fields":{"course_id":"$COURSE","reminders":["2026-03-04T23:00:00.000Z"]}""")
        compose.onNodeWithTag(ITEM_DUE_MOVE_REMINDERS).assertIsOn()
        type(CREATE_DATE, "2026-03-03")

        compose.onNodeWithText(context.getString(R.string.item_due_moved, "2026-03-03 08:00")).assertExists()
        compose.onNodeWithTag(ITEM_DUE_MOVE_REMINDERS).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.item_start_late, "2026-03-05 08:00")).assertExists()
        compose.onNodeWithText(context.getString(R.string.item_due_late, "2026-03-05 08:00")).assertDoesNotExist()
    }

    @Test
    fun `an Item whose course is gone says so, and its words are changed without another`() {
        change("assignment", """"fields":{"course_id":"$COURSE"}""")
        compose.onNodeWithText(text(R.string.create_course_gone)).assertExists()
        type(CREATE_TITLE, "고친 보고서")
        compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { store.db.applied().isNotEmpty() }
        assertEquals(setOf("title"), (store.db.applied().single() as Patch).set.keys)
    }

    @Test
    fun `a card being changed says that its recalls stay, and a new one does not`() {
        compose.runOnIdle { model.creator.start(ItemCreate.CARD) }
        compose.onNodeWithText(text(R.string.cards_changed_keeps)).assertDoesNotExist()

        change("flashcard", """"fields":{}""")

        compose.onNodeWithText(text(R.string.cards_changed_keeps)).assertExists()
    }

    /** Has the form over an Item of [kind] with [members]. */
    private fun change(kind: String, members: String) {
        store.db.hold("""{"id":"$ITEM","kind":"$kind","schema_version":1,"title":"보고서",$members,"rev":1}""")
        val view = UserData(store.db).item(ITEM)!!
        compose.runOnIdle { model.creator.change(view) }
        compose.waitForIdle()
    }

    private fun type(tag: String, value: String) {
        compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
    }

    private fun text(id: Int): String = context.getString(id)

    private fun sentCreates(): List<CreateItem> = store.db.applied().map { it as CreateItem }

    private companion object {
        const val COURSE = "00000000-0000-4000-8000-000000000099"
        const val ITEM = "00000000-0000-4000-8000-0000000000b7"
        const val TIMEOUT = 10_000L
    }
}
