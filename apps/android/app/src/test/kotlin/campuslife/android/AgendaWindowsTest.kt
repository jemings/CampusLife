package campuslife.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import campuslife.android.MainActivity.Destination
import campuslife.android.data.CachedRow
import campuslife.android.ui.AGENDA_CREATE
import campuslife.android.ui.AGENDA_LIST
import campuslife.android.ui.CREATE_SAVE
import campuslife.android.ui.CREATE_SCREEN
import campuslife.android.ui.ITEM_REMINDER_TIME
import campuslife.android.ui.ITEM_SCREEN
import campuslife.android.ui.assertTouchAreasApart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/** "할 일" in each window the app may have (#15 decisions 2, 12 and 15), with letters as wide as they are. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgendaWindowsTest(private val window: String, private val twoPanes: Boolean) {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `an Item and the form show beside the list where there is room for two, and else in its place`() = onAgenda(window) {
        press()
        compose.onNodeWithTag(ITEM_SCREEN).assertIsDisplayed()
        assertListBeside()

        if (!twoPanes) compose.onNode(hasText(app.getString(R.string.item_back))).performClick()
        compose.onNodeWithTag(AGENDA_LIST).performScrollToNode(hasTestTag(AGENDA_CREATE))
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.onNodeWithTag(CREATE_SCREEN).assertIsDisplayed()
        assertListBeside()
    }

    @Test
    fun `all of it is reached at a font scale of 2`() {
        RuntimeEnvironment.setFontScale(2f)
        onAgenda(window) {
            press()
            compose.onNodeWithTag(ITEM_REMINDER_TIME).performScrollTo().assertIsDisplayed()

            compose.onNode(hasText(app.getString(R.string.item_back))).performScrollTo().performClick()
            compose.onNodeWithTag(AGENDA_LIST).performScrollToNode(hasTestTag(AGENDA_CREATE))
            compose.onNodeWithTag(AGENDA_CREATE).assertIsDisplayed().performClick()
            compose.onNodeWithTag(CREATE_SAVE).performScrollTo().assertIsDisplayed()
        }
    }

    /** The list keeps some of the pane, however long what is told above it. */
    @Test
    fun `what failed is told above the list and ended there at a font scale of 2, and the list is reached below it`() {
        RuntimeEnvironment.setFontScale(2f)
        onAgenda(window) {
            val agenda = app.graph.agenda
            runBlocking(Dispatchers.IO) {
                app.graph.db.openHelper.writableDatabase
                    .execSQL("CREATE TRIGGER disk_full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END")
            }
            val title = TITLE.repeat(3)
            app.graph.db.whileBusy {
                compose.runOnIdle {
                    agenda.creator.start()
                    agenda.creator.type { it.copy(title = title) }
                    agenda.creator.save()
                    agenda.creator.cancel()
                }
            }
            compose.waitUntil(TIMEOUT) { agenda.creator.lost.value != null }
            compose.waitForIdle()
            compose.onNodeWithText(app.getString(R.string.create_lost, title, 1)).assertIsDisplayed()

            compose.runOnIdle { agenda.check(agenda.list.value!!.rows.single()) }
            compose.waitUntil(TIMEOUT) { agenda.editor.failed.value.isNotEmpty() }
            compose.waitForIdle()
            compose.onNodeWithText(app.getString(R.string.item_lost, TITLE)).assertIsDisplayed()
            press()
            if (!twoPanes) app.graph.agenda.close()
            compose.waitForIdle()
            compose.onNodeWithContentDescription(app.getString(R.string.told_dismiss_named, title)).performScrollTo().assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertNull(agenda.creator.lost.value)
        }
    }

    /** In a window as wide and tall enough to show it all, as [assertTouchAreasApart] asks. */
    @Test
    fun `touch areas stay apart, with an Item open and with the form`() = onAgenda(window.replace(Regex("h\\d+dp(-land)?"), "h2400dp")) {
        press()
        compose.assertTouchAreasApart()

        app.graph.agenda.close()
        compose.waitForIdle()
        compose.onNodeWithTag(AGENDA_CREATE).performClick()
        compose.waitForIdle()
        compose.assertTouchAreasApart()
    }

    private fun assertListBeside() {
        if (twoPanes) compose.onNodeWithTag(AGENDA_LIST).assertIsDisplayed() else compose.onNodeWithTag(AGENDA_LIST).assertDoesNotExist()
    }

    private fun press() {
        compose.onNodeWithTag(AGENDA_LIST).performScrollToNode(hasText(TITLE, substring = true))
        compose.onNode(hasText(TITLE, substring = true) and hasAnyAncestor(hasTestTag(AGENDA_LIST))).performClick()
        compose.waitForIdle()
    }

    private fun onAgenda(window: String, test: () -> Unit) {
        RuntimeEnvironment.setQualifiers(window)
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(CachedRow("item", ITEM, 1, ROW)) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.AGENDA)
            // A list too low to hold the row has it once scrolled to it.
            compose.waitUntil(TIMEOUT) { app.graph.agenda.list.value?.rows?.isNotEmpty() == true }
            compose.waitForIdle()
            test()
        }
    }

    companion object {
        private const val TIMEOUT = 10_000L
        private const val TITLE = "데이터 구조와 알고리즘 그리고 그 응용에 관한 아주 긴 이름의 보고서"
        private const val ITEM = "00000004-0000-4000-8000-000000000004"

        /** With no due time, it is in the list whatever today is. */
        private const val ROW = """{"id":"$ITEM","kind":"task","schema_version":1,"title":"$TITLE",""" +
            """"fields":{"progress":"planned","reminders":["2026-03-04T01:00:00.000Z"]},"rev":1}"""

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun windows(): List<Array<Any>> = AppShellWindowsTest.windows()
    }
}
