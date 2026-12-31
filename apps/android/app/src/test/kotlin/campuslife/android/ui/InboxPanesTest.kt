package campuslife.android.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.data.Review
import campuslife.android.data.applied
import campuslife.android.data.memoryDatabase
import campuslife.wire.CreateItem
import campuslife.wire.ItemKind
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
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

    @Before
    fun open() {
        store = ModelStore(memoryDatabase())
        for (row in listOf(HubRows.suggestion(1, FIRST), HubRows.capture(3, NOTE), HubRows.capture(4, OTHER))) store.db.cache().put(row)
        model = InboxModel(Review(store.db), store.scope(context = handler()))
    }

    @After
    fun close() {
        store.close()
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    @Test
    fun `two panes show the cards, and beside them what is opened there`() {
        show { TWO_PANES }

        compose.onNodeWithText("AI 제안의 근거를 여는 자리입니다. 이 기기에서는 아직 AI 제안을 처리하지 않습니다.").assertIsDisplayed()
        compose.onNode(hasText(NOTE) and hasAnyAncestor(hasTestTag(LIST_PANE))).assertExists()
    }

    @Test
    fun `one pane shows the cards alone`() {
        show { ONE_PANE }

        compose.onNodeWithText(NOTE).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_none_open)).assertDoesNotExist()
    }

    @Test
    fun `what is typed on each capture stays as the window becomes two panes and one again`() {
        var layout by mutableStateOf(ONE_PANE)
        show { layout }
        typed(HubRows.id(3), "판서")
        typed(HubRows.id(4), "공지")

        for (next in listOf(TWO_PANES, ONE_PANE)) {
            compose.runOnIdle { layout = next }
            compose.waitForIdle()
            for (each in listOf("판서", "공지")) field(each).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `an Item made right after a letter of its title is typed takes the letter`() {
        show { ONE_PANE }
        typed(HubRows.id(3), "3주차")
        val make = compose.onNode(hasText(text(R.string.inbox_make)) and isEnabled()).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

        compose.runOnUiThread {
            model.type(HubRows.id(3)) { it.copy(title = "3주차 판서") }
            make()
        }

        compose.waitUntil(TIMEOUT) { made().isNotEmpty() }
        assertEquals(listOf("3주차 판서"), made())
    }

    @Test
    fun `while an Item is stored its title takes no typing`() = held { live ->
        show(live) { ONE_PANE }
        typed(HubRows.id(3), "판서", live)

        compose.onNode(hasText(text(R.string.inbox_make)) and isEnabled()).performScrollTo().performClick()

        compose.onNode(hasText("판서")).assertIsNotEnabled()
    }

    @Test
    fun `a title typed on a capture that was made into an Item elsewhere is told, to be read until closed`() {
        show { ONE_PANE }
        typed(HubRows.id(3), "판서")

        Review(store.db).makeItem(HubRows.id(3), "다른 이름", ItemKind.TASK)

        val line = context.getString(R.string.inbox_capture_gone, "판서")
        waitFor(line)
        compose.onNodeWithContentDescription(context.getString(R.string.told_dismiss_named, "판서")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(line).assertDoesNotExist()
        assertEquals(InboxModel.Begun(), model.begun.value)
    }

    /** Whether the store had taken the Item is not known to the process that comes after: the Inbox tells it. */
    @Test
    fun `an Item being stored as the process went is told of no more when it was stored, and is there to press when it was not`() {
        val (stored, not) = HubRows.id(3) to HubRows.id(4)
        Review(store.db).makeItem(stored, "판서", ItemKind.TASK)
        val makes = mapOf(stored to InboxModel.Make("판서", "task"), not to InboxModel.Make("공지", "opportunity"))
        model.restore(InboxModel.Begun(makes = makes, asked = makes.keys))

        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(OTHER)

        compose.waitUntil(TIMEOUT) { model.begun.value == InboxModel.Begun(makes = makes - stored) }
        compose.onNodeWithText(context.getString(R.string.inbox_capture_gone, "판서")).assertDoesNotExist()
        field("공지").assertExists()
    }

    private fun typed(capture: String, title: String, model: InboxModel = this.model) {
        compose.runOnIdle { model.type(capture) { InboxModel.Make(title, "task") } }
        compose.waitForIdle()
    }

    private fun field(now: String) = compose.onNode(hasSetTextAction() and hasText(now))

    private fun made(): List<String> = store.db.applied().filterIsInstance<CreateItem>().map { it.data.title }

    private fun show(model: InboxModel = this.model, layout: () -> AppLayout) {
        compose.setContent { InboxScreen(layout(), model) }
        waitFor(NOTE)
    }

    /** Over a model whose writes wait for [busy], in a scope of its own as nothing runs it once the store closes. */
    private fun held(test: (InboxModel) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + busy + handler())
        try {
            test(InboxModel(Review(store.db), scope))
        } finally {
            scope.cancel()
        }
    }

    private fun handler() = CoroutineExceptionHandler { _, thrown -> uncaught += thrown }

    private fun waitFor(text: String) = compose.waitUntil(TIMEOUT) {
        busy.runAll()
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun text(id: Int): String = context.getString(id)

    private companion object {
        const val TIMEOUT = 10_000L
        const val FIRST = "세미나 정리"
        const val NOTE = "칠판 사진"
        const val OTHER = "게시판 사진"
    }
}
