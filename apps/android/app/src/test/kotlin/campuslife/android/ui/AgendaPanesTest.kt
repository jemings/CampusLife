package campuslife.android.ui

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.UserData
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** "할 일" with the list and what is open side by side, or one of them (#15 decisions 9, 15 and 19), over its real model. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w832dp-h750dp-land")
class AgendaPanesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Wednesday 2026-03-04 10:00 in Seoul. */
    private val clock = Clock.fixed(Instant.parse("2026-03-04T01:00:00Z"), ZoneOffset.UTC)
    private val busy = Held()
    private lateinit var store: ModelStore
    private lateinit var model: AgendaModel
    private lateinit var back: OnBackPressedDispatcher

    @Before
    fun open() {
        store = ModelStore(
            Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path).allowMainThreadQueries().build(),
        )
        for (at in 0 until ROWS) store.db.cache().put(CachedRow("item", id(at), at + 1L, row(at)))
        model = AgendaModel(UserData(store.db), clock, store.scope())
    }

    @After
    fun close() = store.close()

    @Test
    fun `two panes show the list and beside it the Item pressed, and until one is pressed say so`() {
        show(TWO_PANES)
        compose.onNodeWithText(text(R.string.agenda_none_open)).assertIsDisplayed()

        press(0)

        assertEquals(id(0), model.openItem.value)
        compose.onNodeWithText(text(R.string.agenda_none_open)).assertDoesNotExist()
        val list = compose.onNodeWithTag(AGENDA_LIST).fetchSemanticsNode().boundsInRoot
        val item = compose.onNodeWithTag(ITEM_SCREEN).fetchSemanticsNode().boundsInRoot
        assertTrue("$list and $item", list.right <= item.left)
    }

    @Test
    fun `one pane shows the Item pressed in place of the list`() {
        show(ONE_PANE)
        compose.onNodeWithText(text(R.string.agenda_none_open)).assertDoesNotExist()

        press(0)

        compose.onNodeWithTag(ITEM_SCREEN).assertIsDisplayed()
        compose.onNodeWithTag(AGENDA_LIST).assertDoesNotExist()
    }

    /** Decision 15: a create form open means no Item open, whichever comes last. */
    @Test
    fun `새 항목 closes the Item open and shows its form there, and a row pressed ends the form`() {
        show(TWO_PANES)
        press(0)

        compose.onNodeWithTag(AGENDA_CREATE).performClick()

        assertNull(model.openItem.value)
        compose.onNodeWithTag(ITEM_SCREEN).assertDoesNotExist()
        compose.onNodeWithTag(CREATE_SCREEN).assertIsDisplayed()
        compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()

        press(1)

        assertNull(model.creator.form.value)
        assertEquals(id(1), model.openItem.value)
        compose.onNodeWithTag(CREATE_SCREEN).assertDoesNotExist()
        compose.onNodeWithTag(ITEM_SCREEN).assertIsDisplayed()
    }

    @Test
    fun `새 항목 pressed again keeps what is typed in the form`() {
        show(TWO_PANES)
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.runOnIdle { model.creator.type { it.copy(title = "새 일") } }

        compose.onNodeWithTag(AGENDA_CREATE).performClick()

        assertEquals("새 일", model.creator.form.value?.draft?.title)
    }

    @Test
    fun `back in two panes closes what is open, and with nothing open is the app's`() = backCloses(TWO_PANES)

    @Test
    fun `back in one pane closes what is open, and with nothing open is the app's`() = backCloses(ONE_PANE)

    private fun backCloses(layout: AppLayout) {
        show(layout)
        assertFalse(back.hasEnabledCallbacks())

        press(0)
        assertTrue(back.hasEnabledCallbacks())
        compose.runOnIdle { back.onBackPressed() }
        compose.waitForIdle()
        assertNull(model.openItem.value)
        compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()
        assertFalse(back.hasEnabledCallbacks())

        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.waitForIdle()
        assertTrue(back.hasEnabledCallbacks())
        compose.runOnIdle { back.onBackPressed() }
        compose.waitForIdle()
        assertNull(model.creator.form.value)
        assertFalse(back.hasEnabledCallbacks())
    }

    @Test
    fun `the list is where it was left as an Item over it closes`() {
        show(ONE_PANE)
        press(ROWS - 1)

        compose.onNodeWithText(text(R.string.item_back)).performClick()

        compose.onNodeWithText(title(ROWS - 1)).assertIsDisplayed()
    }

    @Test
    fun `another Item opened beside the list shows from its top`() {
        show(TWO_PANES, height = 240.dp)
        press(0)
        compose.onNodeWithText(text(R.string.item_reminder_add)).performScrollTo()

        press(1)

        compose.onNodeWithText(text(R.string.item_back)).assertIsDisplayed()
    }

    @Test
    fun `the row of the Item open beside the list is told as the one selected`() {
        show(TWO_PANES)
        val open = isSelected() and hasAnyAncestor(hasTestTag(AGENDA_LIST))
        compose.onAllNodes(open).assertCountEquals(0)

        press(1)

        compose.onNode(open and hasText(title(1), substring = true)).assertIsDisplayed()
        compose.onAllNodes(open).assertCountEquals(1)
    }

    /** #205 decision 1, with the form and the list in sight together: both say it, and either ends it. */
    @Test
    fun `a save lost as a row pressed ended its form is told above the list and on the next form`() {
        // Not of the store's: closing it waits for a scope to end, and none runs what this one dispatches by then.
        val scope = CoroutineScope(SupervisorJob() + busy)
        try {
            val live = AgendaModel(UserData(store.db), clock, scope)
            show(TWO_PANES, model = live)
            store.fillDisk()
            compose.runOnIdle {
                live.creator.start()
                live.creator.type { it.copy(title = "새 일") }
                live.creator.save()
            }
            press(0)
            assertNull(live.creator.form.value)
            val line = context.getString(R.string.create_lost, "새 일", 1)
            waitFor(line)
            assertEquals(id(0), live.openItem.value)

            compose.onNodeWithTag(AGENDA_CREATE).performClick()

            compose.onNode(hasText(line) and hasAnyAncestor(hasTestTag(AGENDA_LIST))).assertIsDisplayed()
            compose.onNode(hasText(line) and hasAnyAncestor(hasTestTag(CREATE_SCREEN))).assertIsDisplayed()
            compose.onAllNodesWithText(text(R.string.create_lost_dismiss))[0].performClick()
            compose.waitForIdle()
            assertNull(live.creator.lost.value)
            assertNotNull(live.creator.form.value)
        } finally {
            scope.cancel()
        }
    }

    private fun show(layout: AppLayout, height: Dp = 700.dp, model: AgendaModel = this.model) {
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            AgendaScreen(layout, model, Modifier.height(height))
        }
        waitFor(title(0))
    }

    private fun press(at: Int) {
        compose.onNodeWithTag(AGENDA_LIST).performScrollToNode(hasText(title(at), substring = true))
        compose.onNode(hasText(title(at), substring = true) and hasAnyAncestor(hasTestTag(AGENDA_LIST))).performClick()
        compose.waitForIdle()
    }

    private fun waitFor(text: String) = compose.waitUntil(10_000) {
        busy.runAll()
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun text(id: Int): String = context.getString(id)

    private fun id(at: Int) = "00000000-0000-4000-8000-0000000000%02x".format(at)

    private fun title(at: Int) = "할 일 %02d번".format(at)

    private fun row(at: Int) = """{"id":"${id(at)}","kind":"task","schema_version":1,"title":"${title(at)}",""" +
        """"due_at":"2026-03-05T01:00:%02d.000Z","fields":{"progress":"planned"},"rev":${at + 1}}""".format(at)

    private companion object {
        const val ROWS = 40
    }
}
