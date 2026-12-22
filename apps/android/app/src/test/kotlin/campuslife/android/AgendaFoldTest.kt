package campuslife.android

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.data.CachedRow
import campuslife.android.data.inTransaction
import campuslife.android.ui.AGENDA_CREATE
import campuslife.android.ui.AGENDA_LIST
import campuslife.android.ui.CREATE_REMINDER_DATE
import campuslife.android.ui.CREATE_SAVE
import campuslife.android.ui.CREATE_SCREEN
import campuslife.android.ui.CREATE_TITLE
import campuslife.android.ui.ITEM_DUE_DATE
import campuslife.android.ui.ITEM_SCREEN
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** "할 일" as the window unfolds to two panes and folds to one, the activity made again each time (#15 decisions 8, 9 and 15). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class AgendaFoldTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val agenda get() = app.graph.agenda

    @Test
    fun `an item being written goes on, cursor and all, as the window unfolds and folds`() = onAgenda { scenario ->
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("중간 보고서")
        compose.onNodeWithTag(CREATE_TITLE).performTextInputSelection(TextRange(3))
        compose.onNodeWithTag(CREATE_REMINDER_DATE).performScrollTo().performTextInput("2026-03-0")

        scenario.becomes(UNFOLDED)
        compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()
        compose.onNodeWithTag(CREATE_TITLE).performScrollTo().performTextInput("고사 ")

        scenario.becomes(AppShellTest.FOLDED)
        compose.onNodeWithTag(AGENDA_LIST).assertDoesNotExist()
        compose.onNodeWithTag(CREATE_REMINDER_DATE).performScrollTo().performTextInput("4")
        compose.waitForIdle()

        val form = agenda.creator.form.value!!
        assertEquals("중간 고사 보고서" to "2026-03-04", form.draft.title to form.reminder.date)
    }

    @Test
    fun `an item being saved as the window unfolds is made once, and its form closes`() = onAgenda { scenario ->
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("새 일")
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread {
            app.graph.db.inTransaction {
                holding.countDown()
                release.await()
            }
        }
        try {
            holding.await()
            compose.onNodeWithTag(CREATE_SAVE).performScrollTo().performClick()
            compose.waitForIdle()

            scenario.becomes(UNFOLDED)

            compose.onNodeWithTag(CREATE_SCREEN).assertIsDisplayed()
            assertEquals(agenda.creator.form.value!!.id, agenda.creator.savingForm.value)
        } finally {
            release.countDown()
            holder.join()
        }

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(CREATE_SCREEN).fetchSemanticsNodes().isEmpty() }
        compose.waitUntil(TIMEOUT) { agenda.items.value.orEmpty().count { it.title == "새 일" } == 1 }
        compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()
    }

    @Test
    fun `the Item open and the due time typed on it stay, beside the list and alone`() = onAgenda { scenario ->
        compose.onNodeWithText("보고서").performClick()
        compose.onNodeWithText(app.getString(R.string.item_due_move)).performScrollTo().performClick()
        compose.onNodeWithTag(ITEM_DUE_DATE).performScrollTo().performTextInput("2026-03-0")

        scenario.becomes(UNFOLDED)
        compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()
        compose.onNodeWithTag(ITEM_DUE_DATE).performScrollTo().performTextInput("5")

        scenario.becomes(AppShellTest.FOLDED)
        compose.onNodeWithTag(AGENDA_LIST).assertDoesNotExist()
        compose.onNodeWithTag(ITEM_SCREEN).assertIsDisplayed()
        assertEquals(ITEM to "2026-03-05", agenda.openItem.value to agenda.editor.due.value?.date)
    }

    @Test
    fun `with the keyboard up what is typed stays, and its field is seen above the keyboard`() = onAgenda { scenario ->
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("중간 ")
        scenario.keyboard(KEYBOARD)

        for (window in listOf(UNFOLDED, AppShellTest.FOLDED)) {
            scenario.becomes(window)
            scenario.keyboard(KEYBOARD)
            compose.waitForIdle()

            val field = compose.onNodeWithTag(CREATE_TITLE).performScrollTo().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val height = compose.onRoot().fetchSemanticsNode().size.height
            assertTrue("$window: $field", field.bottom <= height - KEYBOARD)
        }
        compose.onNodeWithTag(CREATE_TITLE).performTextInput("보고서")
        compose.waitForIdle()
        assertEquals("중간 보고서", agenda.creator.form.value?.draft?.title)
    }

    @Test
    fun `a reminder of an Item this phone does not have says so beside the list, and the form there ends`() = onAgenda { scenario ->
        scenario.becomes(UNFOLDED)
        compose.onNodeWithTag(AGENDA_CREATE).performClick()

        scenario.onActivity {
            val launched = it.intent
            it.onNewIntent(Intent(AlarmScheduler.ACTION_SHOW_ITEM).putExtra(AlarmScheduler.EXTRA_ITEM_ID, MISSING))
            it.intent = launched
        }
        compose.waitForIdle()

        assertNull(agenda.creator.form.value)
        compose.onNode(hasText(app.getString(R.string.item_missing)) and hasAnyAncestor(hasTestTag(ITEM_SCREEN))).assertIsDisplayed()
        compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed()
    }

    private fun onAgenda(test: (ActivityScenario<MainActivity>) -> Unit) {
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(CachedRow("item", ITEM, 1, ROW)) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.AGENDA)
            compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText("보고서")).fetchSemanticsNodes().isNotEmpty() }
            test(scenario)
        }
    }

    private fun ActivityScenario<MainActivity>.becomes(window: String) {
        RuntimeEnvironment.setQualifiers(window)
        recreate()
        compose.waitForIdle()
    }

    private companion object {
        const val UNFOLDED = "w750dp-h832dp"
        const val KEYBOARD = 300
        const val TIMEOUT = 10_000L
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val MISSING = "00000005-0000-4000-8000-000000000005"
        const val ROW = """{"id":"$ITEM","kind":"task","schema_version":1,"title":"보고서","fields":{"progress":"planned"},"rev":1}"""
    }
}
