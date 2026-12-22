package campuslife.android.ui

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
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
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.OutboxRow
import campuslife.android.data.Review
import campuslife.android.data.TransferState
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.Progress
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The Inbox in one pane and in two, and what becomes of what was typed on it (#15 decisions 9, 10 and 19). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h900dp")
class InboxPanesTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val uncaught = ConcurrentLinkedQueue<Throwable>()
    private val busy = Held()
    private lateinit var store: ModelStore
    private lateinit var model: InboxModel
    private lateinit var back: OnBackPressedDispatcher

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        for (row in listOf(HubRows.suggestion(1, FIRST), HubRows.suggestion(2, SECOND), HubRows.capture(3, NOTE))) store.db.cache().put(row)
        model = InboxModel(Review(store.db, SEOUL), store.scope(context = handler()))
    }

    @After
    fun close() = store.close()

    @Test
    fun `two panes show the cards and beside them the editor, and until one is opened say so`() {
        show(TWO_PANES)
        compose.onNodeWithText(text(R.string.inbox_none_open)).assertIsDisplayed()

        edit(FIRST)

        compose.onNodeWithText(text(R.string.inbox_none_open)).assertDoesNotExist()
        title(FIRST).assertIsDisplayed()
        compose.onNode(hasText(NOTE) and inList).assertExists()
        assertEquals(FIRST, paneTitle())
        compose.onNode(isSelected() and inList and hasAnyDescendant(hasText(FIRST))).assertExists()
        compose.onNode(hasText(text(R.string.inbox_editing)) and inList).assertExists()
    }

    @Test
    fun `one pane shows the editor in place of the cards`() {
        show(ONE_PANE)
        edit(FIRST)

        title(FIRST).assertIsDisplayed()
        compose.onNodeWithText(NOTE).assertDoesNotExist()
    }

    /** The card beside the editor takes a press as a phone's list never did while one was open. */
    @Test
    fun `what was typed on a card is there again after another was opened over it`() {
        show(TWO_PANES)
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")

        edit(SECOND)
        title(SECOND).assertIsDisplayed()
        compose.onNodeWithText("고친 제목").assertDoesNotExist()
        // It is kept, which the card says, and is not accepted without it by a press that does not mention it.
        compose.onNode(hasText(text(R.string.inbox_edit_kept)) and beside(FIRST)).assertExists()
        compose.onNode(hasText(text(R.string.inbox_accept)) and beside(FIRST)).assertDoesNotExist()

        edit(FIRST)
        title("고친 제목").assertIsDisplayed()
    }

    @Test
    fun `back closes the editor beside the cards, and with none open is the app's`() = backCloses(TWO_PANES)

    @Test
    fun `back closes the editor in one pane, and with none open is the app's`() = backCloses(ONE_PANE)

    private fun backCloses(layout: AppLayout) {
        show(layout)
        assertFalse(back.hasEnabledCallbacks())
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")

        assertTrue(back.hasEnabledCallbacks())
        compose.runOnIdle { back.onBackPressed() }
        compose.waitForIdle()

        compose.onNodeWithText("고친 제목").assertDoesNotExist()
        compose.onNodeWithText(NOTE).assertIsDisplayed()
        assertFalse(back.hasEnabledCallbacks())
        edit(FIRST)
        title(FIRST).assertIsDisplayed()
    }

    @Test
    fun `what is typed stays as the window becomes two panes and one again`() {
        var layout by mutableStateOf(ONE_PANE)
        show { layout }
        edit(FIRST)
        title(FIRST).performTextReplacement("고친")

        for (next in listOf(TWO_PANES, ONE_PANE)) {
            compose.runOnIdle { layout = next }
            compose.waitForIdle()
            title("고친").assertIsDisplayed()
        }
    }

    @Test
    fun `a card decided on another device while it is edited says so, and what was typed is there to read until closed`() {
        show(ONE_PANE)
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")

        store.db.cache().put(HubRows.suggestion(1, FIRST, state = "dismissed", rev = 2))

        waitFor(text(R.string.inbox_gone))
        compose.onNodeWithText("고친 제목", substring = true).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.create_lost_dismiss)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(NOTE).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_gone)).assertDoesNotExist()
    }

    @Test
    fun `a card decided on another device after another was opened over its edits is told over the cards`() {
        show(TWO_PANES)
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")
        edit(SECOND)

        store.db.cache().put(HubRows.suggestion(1, FIRST, state = "dismissed", rev = 2))

        val line = context.getString(R.string.inbox_edit_gone, FIRST)
        waitFor(line)
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.told_dismiss_named, FIRST)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(line).assertDoesNotExist()
        title(SECOND).assertIsDisplayed()
    }

    @Test
    fun `an edited accept a full disk stops is told on its editor, which keeps what was typed`() {
        show(ONE_PANE)
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")
        store.fillDisk()

        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()

        waitFor(text(R.string.inbox_edit_not_sent))
        title("고친 제목").assertExists()
        assertEquals(emptyList<Throwable>(), uncaught.toList())

        store.freeDisk()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { sent().size == 1 }
        assertTrue(sent().single().body, "고친 제목" in sent().single().body)
    }

    @Test
    fun `an edited accept that fails after another card was opened is told over the cards, and 열기 brings the edits back`() = held { live ->
        show(live) { TWO_PANES }
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")
        store.fillDisk()
        compose.onNode(hasText(text(R.string.inbox_accept)) and hasAnyAncestor(hasTestTag(DETAIL_PANE))).performScrollTo().performClick()
        edit(SECOND)

        val line = context.getString(R.string.inbox_edit_lost, FIRST)
        waitFor(line)
        compose.onNodeWithText(line).assertIsDisplayed()
        title(SECOND).assertIsDisplayed()

        compose.onNodeWithContentDescription(context.getString(R.string.told_open_named, FIRST)).performClick()
        compose.waitForIdle()
        title("고친 제목").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_edit_not_sent)).assertExists()
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    @Test
    fun `an edited accept that fails after back closed its editor is told over the cards`() = held { live ->
        show(live) { ONE_PANE }
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")
        store.fillDisk()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitForIdle()
        compose.runOnIdle { back.onBackPressed() }

        val line = context.getString(R.string.inbox_edit_lost, FIRST)
        waitFor(line)
        compose.onNodeWithText(line).assertIsDisplayed()
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    @Test
    fun `while an edited accept is stored its cells take no typing`() = held { live ->
        show(live) { ONE_PANE }
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")

        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()

        compose.onNode(hasText("고친 제목")).assertIsNotEnabled()
    }

    @Test
    fun `a dismissal and an Item of a capture a full disk stops are each told over the cards`() {
        show(ONE_PANE)
        store.fillDisk()

        compose.onNode(hasText(text(R.string.inbox_dismiss)) and beside(FIRST)).performScrollTo().performClick()
        val dismissal = context.getString(R.string.inbox_dismiss_lost, FIRST)
        waitFor(dismissal)
        compose.onNodeWithText(dismissal).assertIsDisplayed()

        compose.onNodeWithText(text(R.string.inbox_make_title)).performScrollTo().performTextReplacement("3주차 판서")
        compose.onNode(hasText(text(R.string.kind_note)) and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.inbox_make)).performScrollTo().performClick()
        val made = context.getString(R.string.inbox_make_lost, "3주차 판서")
        waitFor(made)
        compose.onNodeWithText(made).assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("3주차 판서")).assertExists()
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    /** Both come before the screen is drawn again, as when it is slow. */
    @Test
    fun `an accept pressed right after a letter is typed takes the letter`() {
        show(ONE_PANE)
        edit(FIRST)
        val accept = pressOf(R.string.inbox_accept)

        compose.runOnUiThread {
            model.change { it.copy(changes = it.changes + (Cell.TITLE to CellValue.Text("고친 제목"))) }
            accept()
        }

        compose.waitUntil(TIMEOUT) { sent().size == 1 }
        assertTrue(sent().single().body, "고친 제목" in sent().single().body)
    }

    @Test
    fun `an Item made right after a letter of its title is typed takes the letter`() {
        show(ONE_PANE)
        compose.onNodeWithText(text(R.string.inbox_make_title)).performScrollTo().performTextReplacement("3주차")
        compose.onNode(hasText(text(R.string.kind_note)) and hasClickAction()).performScrollTo().performClick()
        val make = pressOf(R.string.inbox_make)

        compose.runOnUiThread {
            model.type(HubRows.id(3)) { it.copy(title = "3주차 판서") }
            make()
        }

        compose.waitUntil(TIMEOUT) { sent().isNotEmpty() }
        assertTrue(sent().first().body, "3주차 판서" in sent().first().body)
    }

    /** What was typed is not what failed: it is kept, and only the dismissal is told. */
    @Test
    fun `a dismissal that fails on a card with edits kept is told as one, and keeps them`() {
        show(TWO_PANES)
        edit(FIRST)
        title(FIRST).performTextReplacement("고친 제목")
        edit(SECOND)
        store.fillDisk()

        compose.onNode(hasText(text(R.string.inbox_dismiss)) and beside(FIRST)).performScrollTo().performClick()
        compose.waitUntil(TIMEOUT) { model.begun.value.failed.isNotEmpty() }
        compose.waitForIdle()

        compose.onNodeWithText(context.getString(R.string.inbox_edit_lost, FIRST)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.inbox_dismiss_lost, FIRST)).assertIsDisplayed()
        edit(FIRST)
        title("고친 제목").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_edit_not_sent)).assertDoesNotExist()
    }

    /** As one of another build: the note this card proposes has no progress. */
    @Test
    fun `an edit brought back with a cell its card lacks opens without it`() {
        val typed = mapOf(Cell.TITLE to CellValue.Text("고친 제목"), Cell.PROGRESS to CellValue.OfProgress(Progress.IN_PROGRESS))
        val id = HubRows.id(1)
        model.restore(InboxModel.Begun(open = id, edits = mapOf(id to InboxModel.Edit(FIRST, typed))))
        compose.setContent { InboxScreen(ONE_PANE, model) }

        waitFor("고친 제목")
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()

        compose.waitUntil(TIMEOUT) { sent().size == 1 }
        assertTrue(sent().single().body, "고친 제목" in sent().single().body)
    }

    /** Whether the store had taken the accept is not known: only a card seen decided says it had. */
    @Test
    fun `an accept being stored as the process went is told, with what was typed, when its card is gone`() {
        val gone = HubRows.id(9)
        val edit = InboxModel.Edit("지워진 제안", mapOf(Cell.TITLE to CellValue.Text("고친 제목")))
        model.restore(InboxModel.Begun(edits = mapOf(gone to edit), asked = mapOf(gone to 0L)))
        compose.setContent { InboxScreen(ONE_PANE, model) }

        waitFor(context.getString(R.string.inbox_edit_gone, "지워진 제안"))
        assertEquals(edit, model.begun.value.edits[gone])
    }

    /** The accept was stored as the process went, and the Hub refused it since: the process has what was typed back. */
    @Test
    fun `a refused accept whose changes are here again does not say that they are not`() {
        val id = HubRows.id(1)
        val changes = mapOf(Cell.TITLE to CellValue.Text("고친 제목"))
        val review = Review(store.db, SEOUL)
        assertTrue(review.accept(id, changes))
        store.db.outbox().move(sent().single().seq, TransferState.REJECTED.column)
        model.restore(InboxModel.Begun(edits = mapOf(id to InboxModel.Edit(FIRST, changes))))
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_decide_again))

        compose.onNodeWithText(text(R.string.inbox_refused_edits)).assertDoesNotExist()
    }

    private fun pressOf(button: Int): () -> Boolean =
        compose.onNodeWithText(text(button)).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

    private val inList = hasAnyAncestor(hasTestTag(LIST_PANE))

    /** In the card called [title], whose texts and buttons lie side by side in what a screen reader is given. */
    private fun beside(title: String) = hasAnySibling(hasText(title))

    private fun edit(title: String) {
        compose.onNode(hasText(text(R.string.inbox_edit)) and hasClickAction() and beside(title)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** The title in the editor open, as it reads now. */
    private fun title(now: String) = compose.onNode(hasSetTextAction() and hasText(now))

    private fun paneTitle(): String? =
        compose.onNodeWithTag(DETAIL_PANE).fetchSemanticsNode().config.getOrNull(SemanticsProperties.PaneTitle)

    private fun show(layout: AppLayout) = show { layout }

    private fun show(model: InboxModel = this.model, layout: () -> AppLayout) {
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            InboxScreen(layout(), model)
        }
        waitFor(NOTE)
    }

    /** Over a model whose writes wait for [busy], in a scope of its own as nothing runs it once the store closes. */
    private fun held(test: (InboxModel) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + busy + handler())
        try {
            test(InboxModel(Review(store.db, SEOUL), scope))
        } finally {
            scope.cancel()
        }
    }

    private fun handler() = CoroutineExceptionHandler { _, thrown -> uncaught += thrown }

    private fun sent(): List<OutboxRow> = store.db.outbox().inState(TransferState.PENDING.column)

    private fun waitFor(text: String) = compose.waitUntil(TIMEOUT) {
        busy.runAll()
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun text(id: Int): String = context.getString(id)

    private companion object {
        const val TIMEOUT = 10_000L
        const val FIRST = "세미나 정리"
        const val SECOND = "장학금 안내"
        const val NOTE = "칠판 사진"
        val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
