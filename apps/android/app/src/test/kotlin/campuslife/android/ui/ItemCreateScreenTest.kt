package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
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
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.HubCopies
import campuslife.android.data.SyncMeta
import campuslife.android.data.SyncStore
import campuslife.android.data.UserData
import campuslife.wire.CreateItem
import campuslife.wire.DateValue
import campuslife.wire.ItemKind
import campuslife.wire.MutationSerializer
import campuslife.wire.wireJson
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
    private lateinit var sync: SyncStore
    private lateinit var model: AgendaModel
    private var writes = 0

    @Before
    fun open() {
        store = ModelStore(
            Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path).allowMainThreadQueries().build(),
        )
        sync = SyncStore(store.db, BlobFiles(File(folder.root, "blobs")), clock, HubCopies(folder.newFolder(), clock))
        store.db.syncMeta().put(SyncMeta(hubId = HUB, epoch = EPOCH, cursor = 0))
        model = AgendaModel(UserData(store.db) { writes += 1 }, clock, store.scope())
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(AGENDA_CREATE).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.waitForIdle()
    }

    @After
    fun close() = store.close()

    @Test
    fun `the form makes a task or an event, and no other kind`() {
        compose.onNodeWithText(text(R.string.kind_task)).assertExists()
        compose.onNodeWithText(text(R.string.kind_event)).assertExists()
        for (other in listOf(R.string.kind_assignment, R.string.kind_exam, R.string.kind_note)) {
            compose.onNodeWithText(text(other)).assertDoesNotExist()
        }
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

    private fun type(tag: String, value: String) {
        compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
    }

    private fun text(id: Int): String = context.getString(id)

    private fun sentCreates(): List<CreateItem> = sync.nextBatch().map { wireJson.decodeFromString(MutationSerializer, it.body) as CreateItem }

    private companion object {
        const val HUB = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val EPOCH = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
        const val TIMEOUT = 10_000L
    }
}
