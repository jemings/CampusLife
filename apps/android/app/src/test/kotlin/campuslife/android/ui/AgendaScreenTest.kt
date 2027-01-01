package campuslife.android.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.agenda.AgendaList
import campuslife.android.agenda.AgendaList.Fold
import campuslife.android.data.UserData
import campuslife.wire.ItemKind
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The "할 일" tab's composables (#117): what a row shows, what pressing it reports, and the read-only Item screen. */
@RunWith(AndroidJUnit4::class)
class AgendaScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val today = LocalDate.of(2026, 3, 4)
    private val opened = mutableListOf<String>()
    private val checked = mutableListOf<String>()
    private val unchecked = mutableListOf<String>()
    private var undone = 0
    private var dismissed = 0
    private val held = Held()
    private val scope = CoroutineScope(SupervisorJob() + held)

    @After
    fun close() = scope.cancel()

    @Test
    fun `a row pressed is reported by its item id, and the list stays`() {
        val report = view(REPORT, "보고서", "task", """{"progress":"planned"}""", due = "\"2026-03-04T05:00:00.000Z\"")
        rows(AgendaList.of(listOf(report), emptySet(), today))

        compose.onNodeWithText("보고서").performClick()

        assertEquals(listOf(REPORT), opened)
        compose.onNodeWithTag(AGENDA_LIST).assertExists()
        compose.onNodeWithText(text(R.string.agenda_today)).assertExists()
        compose.onNodeWithText("${text(R.string.cell_due_at)} · 2026-03-04 14:00").assertExists()
    }

    @Test
    fun `a check box checks an open row and unchecks a completed one, and 되돌리기 shows while it can take one back`() {
        val open = view(REPORT, "보고서", "task", """{"progress":"planned"}""", due = "\"2026-03-04T05:00:00.000Z\"")
        val done = view(READING, "읽기", "task", """{"progress":"completed"}""", due = "\"2026-03-05T05:00:00.000Z\"")
        rows(AgendaList.of(listOf(open, done), emptySet(), today), undoable = true)

        compose.onNodeWithContentDescription(text(R.string.agenda_check_named, "보고서")).assertIsOff().performClick()
        compose.onNodeWithContentDescription(text(R.string.agenda_check_named, "읽기")).assertIsOn().performClick()
        compose.onNodeWithText(text(R.string.agenda_undo)).performClick()

        assertEquals(listOf(REPORT), checked)
        assertEquals(listOf(READING), unchecked)
        assertEquals(1, undone)
        assertEquals(emptyList<String>(), opened)
    }

    @Test
    fun `a cancelled row and a kind without progress have no check box, and nothing to take back shows no 되돌리기`() {
        val cancelled = view(REPORT, "취소한 일", "task", """{"progress":"cancelled"}""", due = "\"2026-03-04T05:00:00.000Z\"")
        val exam = view(READING, "중간고사", "exam", """{"course_id":"$COURSE"}""", due = "\"2026-03-04T06:00:00.000Z\"")
        rows(AgendaList.of(listOf(cancelled, exam), emptySet(), today))

        compose.onNodeWithContentDescription(text(R.string.agenda_check_named, "취소한 일")).assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.agenda_check_named, "중간고사")).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.agenda_undo)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.progress_cancelled), substring = true).assertExists()
    }

    @Test
    fun `a row another device's value won over says so`() {
        val lost = view(REPORT, "보고서", "task", """{"progress":"planned"}""", due = "\"2026-03-04T05:00:00.000Z\"")
        rows(AgendaList.of(listOf(lost), setOf(REPORT), today))

        compose.onNodeWithText(text(R.string.agenda_conflict)).assertExists()
    }

    @Test
    fun `nothing to show says so, and the buckets show only with rows`() {
        rows(AgendaList.of(emptyList(), emptySet(), today))

        compose.onNodeWithText(text(R.string.agenda_empty)).assertExists()
        compose.onNodeWithText(text(R.string.agenda_today)).assertDoesNotExist()
    }

    /** #205 decision 1: a create form's save the store failed after the form closed is told above the list, until 닫기. */
    @Test
    fun `a save lost after its form closed shows above the list, and 닫기 reports dismissing it`() {
        rows(AgendaList.of(emptyList(), emptySet(), today), lost = ItemCreator.Lost("동아리", 4))

        compose.onNodeWithText(text(R.string.create_lost, "동아리", 4)).assertExists()
        compose.onNodeWithText(text(R.string.item_failed)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.create_lost_dismiss)).performClick()

        assertEquals(1, dismissed)
    }

    /** #205 decision 4: a check the store failed says so above the list. */
    @Test
    fun `a check or an edit the store failed says so above the list, and leads to its Item`() {
        val report = view(REPORT, "보고서", "task", """{"progress":"planned"}""", due = "\"2026-03-04T05:00:00.000Z\"")
        rows(AgendaList.of(emptyList(), emptySet(), today), editsFailed = listOf(report))

        compose.onNodeWithText(text(R.string.item_lost, "보고서")).assertExists()
        compose.onNodeWithContentDescription(text(R.string.told_open_named, "보고서")).performClick()
        compose.onNodeWithContentDescription(text(R.string.told_dismiss_named, "보고서")).performClick()
        assertEquals(listOf(REPORT), opened)
        assertEquals(1, dismissed)
    }

    /**
     * #205 decision 2: while a form's save is stored its fields and its press are locked, and its cancel is not; a form
     * opened meanwhile takes typing, though it waits for that save to press its own.
     */
    @Test
    fun `while its save is stored the form takes no typing and its cancel still closes it, and a form opened meanwhile takes typing`() {
        val creator = ItemCreator({ items, _ -> items.map { "id" } }, scope)
        creator.start()
        creator.type { it.copy(title = "보고서") }
        creator.save()
        compose.setContent { ItemCreateScreen(creator, courses = emptyList()) }

        for (tag in listOf(CREATE_TITLE, CREATE_REPEAT, CREATE_DATE, CREATE_TIME, CREATE_REMINDER_DATE, CREATE_REMINDER_TIME, CREATE_SAVE)) {
            compose.onNodeWithTag(tag).assertIsNotEnabled()
        }
        compose.onNodeWithText(text(R.string.kind_event)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.item_reminder_add)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.item_cancel)).assertIsEnabled().performClick()
        assertNull(creator.form.value)

        creator.start()
        compose.waitForIdle()
        compose.onNodeWithTag(CREATE_TITLE).assertIsEnabled()
        compose.onNodeWithText(text(R.string.kind_event)).assertIsEnabled()
        compose.onNodeWithTag(CREATE_SAVE).assertIsNotEnabled()
    }

    /** #205 decision 1: the save of a form closed meanwhile failed: the form open now says so, not that its own failed. */
    @Test
    fun `a save lost after its form closed shows on the form open now, not as its own failure, and 닫기 ends it`() {
        val creator = ItemCreator({ _, _ -> throw IllegalStateException("disk full") }, scope)
        creator.start()
        creator.type { it.copy(title = "보고서") }
        creator.save()
        creator.cancel()
        held.runAll()
        creator.start()
        compose.setContent { ItemCreateScreen(creator, courses = emptyList()) }

        compose.onNodeWithText(text(R.string.create_lost, "보고서", 1)).assertExists()
        compose.onNodeWithText(text(R.string.create_failed)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.create_lost_dismiss)).performClick()

        compose.onNodeWithText(text(R.string.create_lost, "보고서", 1)).assertDoesNotExist()
        assertNull(creator.lost.value)
    }

    @Test
    fun `the Item screen shows its kind, progress, dates and reminders in Seoul, and its back reports closing`() {
        val report = view(
            REPORT,
            "보고서",
            "task",
            """{"progress":"in_progress","reminders":["2026-03-04T00:00:00.000Z"]}""",
            due = "\"2026-03-04T14:59:00.000Z\"",
        )
        var closed = 0
        compose.setContent { ItemScreen(ItemShown.of(report), conflicted = true, onClose = { closed++ }) }

        compose.onNodeWithText("보고서").assertExists()
        compose.onNodeWithText(text(R.string.kind_task)).assertExists()
        compose.onNodeWithText("${text(R.string.cell_progress)} · ${text(R.string.progress_in_progress)}").assertExists()
        compose.onNodeWithText("${text(R.string.cell_due_at)} · 2026-03-04 23:59").assertExists()
        compose.onNodeWithText("2026-03-04 09:00").assertExists()
        compose.onNodeWithText(text(R.string.agenda_conflict)).assertExists()
        compose.onNodeWithText(text(R.string.item_back)).performClick()
        assertEquals(1, closed)
    }

    /** What the Capture said is read from the Item made of it, as the Inbox shows it no more. */
    @Test
    fun `a long body is read whole when it is asked for, and so is what the Capture said beyond it`() {
        val (body, whole) = listOf("본문의", "원본의").map { which -> (1..2_000).joinToString("\n") { "$which %04d번째 줄".format(it) } }
        val report = view(REPORT, "보고서", "task", """{"progress":"planned"}""", due = "\"2026-03-04T14:59:00.000Z\"")
        val item = report.copy(row = JsonObject(report.row + ("body" to JsonPrimitive(body))))
        compose.setContent { ItemScreen(ItemShown.of(item), conflicted = false, onClose = {}, beyondBody = { id -> whole.takeIf { id == REPORT } }) }

        for ((button, last) in listOf(R.string.words_whole to "본문의 2000번째 줄", R.string.words_original to "원본의 2000번째 줄")) {
            compose.waitUntil(5_000) { compose.onAllNodesWithText(text(button)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(last, substring = true).assertDoesNotExist()
            compose.onNodeWithText(text(button)).performScrollTo().performClick()

            compose.onNodeWithTag(WHOLE_TEXT).performScrollToNode(hasText(last, substring = true))
            compose.onNodeWithText(last, substring = true).assertExists()
            compose.onNodeWithText(text(R.string.capture_close)).performClick()
        }
    }

    @Test
    fun `an Item this device does not have shows that, not an empty screen`() {
        compose.setContent { ItemScreen(ItemShown.of(null), conflicted = false, onClose = {}) }

        compose.onNodeWithText(text(R.string.item_missing)).assertExists()
    }

    @Test
    fun `the done items are folded at the end until they are asked for, and are opened and unchecked as the others`() {
        val open = view(REPORT, "보고서", "task", """{"progress":"planned"}""", due = "\"2026-03-04T05:00:00.000Z\"")
        val done = view(READING, "읽기", "task", """{"progress":"completed"}""", due = "\"2026-03-02T05:00:00.000Z\"")
        var shown by mutableStateOf(emptySet<Fold>())
        compose.setContent {
            AgendaRows(
                AgendaList.of(listOf(open, done), emptySet(), today),
                undoable = false,
                lost = null,
                onOpen = { opened += it },
                onCheck = { checked += it.itemId },
                onUncheck = { unchecked += it.itemId },
                onUndo = {},
                onDismissLost = {},
                unfolded = shown,
                onFold = { shown = if (it in shown) shown - it else shown + it },
            )
        }

        compose.onNodeWithText("읽기").assertDoesNotExist()
        compose.onNodeWithText("완료 1개 펼치기").performClick()
        compose.onNodeWithText("읽기").performClick()
        compose.onNodeWithContentDescription(text(R.string.agenda_check_named, "읽기")).assertIsOn().performClick()
        assertEquals(listOf(READING), opened)
        assertEquals(listOf(READING), unchecked)

        compose.onNodeWithText("완료 1개 접기").performClick()
        compose.onNodeWithText("읽기").assertDoesNotExist()
        compose.onNodeWithText("보고서").assertExists()
    }

    @Test
    fun `what is long past or far ahead is folded at the end, and is opened and checked from there`() {
        val past = view(REPORT, "보고서", "task", """{"progress":"planned"}""", due = "\"2025-12-04T05:00:00.000Z\"")
        val ahead = view(READING, "읽기", "task", """{"progress":"planned"}""", due = "\"2026-09-02T05:00:00.000Z\"")
        var shown by mutableStateOf(emptySet<Fold>())
        compose.setContent {
            AgendaRows(
                AgendaList.of(listOf(past, ahead), emptySet(), today),
                undoable = false,
                lost = null,
                onOpen = { opened += it },
                onCheck = { checked += it.itemId },
                onUncheck = {},
                onUndo = {},
                onDismissLost = {},
                unfolded = shown,
                onFold = { shown = if (it in shown) shown - it else shown + it },
            )
        }

        compose.onNodeWithText(text(R.string.agenda_empty)).assertDoesNotExist()
        for (title in listOf("보고서", "읽기")) compose.onNodeWithText(title).assertDoesNotExist()
        compose.onNodeWithText("지난 할 일 1개 펼치기").performClick()
        compose.onNodeWithText("읽기").assertDoesNotExist()
        compose.onNodeWithText("보고서").performClick()
        compose.onNodeWithText("나중 1개 펼치기").performClick()
        compose.onNodeWithContentDescription(text(R.string.agenda_check_named, "읽기")).performClick()
        assertEquals(listOf(REPORT), opened)
        assertEquals(listOf(READING), checked)

        compose.onNodeWithText("지난 할 일 1개 접기").performClick()
        compose.onNodeWithText("보고서").assertDoesNotExist()
        compose.onNodeWithText("읽기").assertExists()
    }

    @Test
    fun `all of many done items are reached`() {
        val done = List(300) { n ->
            view("00000000-0000-4000-8000-%012x".format(n), "끝낸 일 $n", "task", """{"progress":"completed"}""", due = "\"2026-03-02T05:00:00.000Z\"")
        }
        compose.setContent {
            AgendaRows(AgendaList.of(done, emptySet(), today), false, null, {}, {}, {}, {}, {}, unfolded = setOf(Fold.DONE))
        }

        compose.onNodeWithText("완료 300개 접기").assertExists()
        compose.onNodeWithText(text(R.string.agenda_empty)).assertDoesNotExist()
        for (n in listOf(0, 299)) {
            compose.onNodeWithTag(AGENDA_LIST).performScrollToNode(hasText("끝낸 일 $n"))
            compose.onNodeWithText("끝낸 일 $n").assertExists()
        }
    }

    private fun rows(list: AgendaList, undoable: Boolean = false, lost: ItemCreator.Lost? = null, editsFailed: List<UserData.ItemView> = emptyList()) {
        compose.setContent {
            AgendaRows(
                list,
                undoable,
                lost,
                onOpen = { opened += it },
                onCheck = { checked += it.itemId },
                onUncheck = { unchecked += it.itemId },
                onUndo = { undone++ },
                onDismissLost = { dismissed++ },
                editsFailed = editsFailed,
                onDismissEdit = { dismissed++ },
            )
        }
    }

    private fun view(id: String, title: String, kind: String, fields: String, due: String): UserData.ItemView {
        val row = Json.parseToJsonElement(
            """{"id":"$id","kind":"$kind","schema_version":1,"title":"$title","due_at":$due,"fields":$fields,"rev":1}""",
        ) as JsonObject
        return UserData.ItemView(id, ItemKind(kind), row)
    }

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private companion object {
        const val REPORT = "00000000-0000-4000-8000-0000000000a1"
        const val READING = "00000000-0000-4000-8000-0000000000a2"
        const val COURSE = "0b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"
    }
}
