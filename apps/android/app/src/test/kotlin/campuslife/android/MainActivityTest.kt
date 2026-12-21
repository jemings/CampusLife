package campuslife.android

import android.app.AlarmManager
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.data.CachedRow
import campuslife.android.ui.INBOX_BADGE
import campuslife.android.ui.INBOX_LIST
import campuslife.android.ui.MaterialsModel
import campuslife.android.ui.cardKey
import campuslife.wire.Material
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

@RunWith(AndroidJUnit4::class)
class MainActivityTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun `the main screen shows the app name`() {
        compose.onNodeWithText("CampusLife").assertIsDisplayed()
    }

    @Test
    fun `opening the app plans the alarms, off the main thread`() {
        val alarms = compose.activity.getSystemService(AlarmManager::class.java)

        compose.waitUntil(10_000) { shadowOf(alarms).scheduledAlarms.isNotEmpty() }
    }

    @Test
    fun `the record tab's photo opens the camera on the capture tab`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph

        compose.runOnUiThread { compose.activity.photoFromRecording() }
        compose.waitForIdle()

        assertTrue(graph.capture.camera.value)
        compose.onNodeWithText(compose.activity.getString(R.string.tab_capture)).assertIsSelected()
        compose.runOnUiThread { graph.capture.closeCamera() }
    }

    @Test
    fun `leaving the capture tab closes the camera, and coming back does not open it`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        tab(R.string.tab_capture)
        compose.runOnIdle { graph.capture.openCamera() }

        tab(R.string.tab_settings)
        compose.waitForIdle()

        assertFalse(graph.capture.camera.value)
        tab(R.string.tab_capture)
        compose.waitForIdle()
        assertFalse(graph.capture.camera.value)
    }

    /** Presses the tab named [name], scrolled into view first: the tab row scrolls, and a narrow screen hides some. */
    private fun tab(name: Int) {
        compose.onNodeWithText(compose.activity.getString(name)).performScrollTo().performClick()
        compose.onNodeWithText(compose.activity.getString(name)).assertIsSelected()
    }

    @Test
    fun `a pre-class notification opens the recording tab`() {
        assertEquals(MainActivity.Destination.RECORD, MainActivity.tabFor(Intent(AlarmScheduler.ACTION_RECORD)))
        assertEquals(MainActivity.Destination.LINK, MainActivity.tabFor(Intent(Intent.ACTION_MAIN)))
        assertEquals(MainActivity.Destination.LINK, MainActivity.tabFor(null))
    }

    @Test
    fun `a reminder's notification opens the 할 일 tab, and the item it names is read once, a UUID or none`() {
        assertEquals(MainActivity.Destination.AGENDA, MainActivity.tabFor(showItem(ITEM)))
        assertEquals(ITEM, MainActivity.itemFor(showItem(ITEM)))
        assertNull(MainActivity.itemFor(showItem("../$ITEM")))
        assertNull(MainActivity.itemFor(Intent(AlarmScheduler.ACTION_SHOW_ITEM)))
        assertNull(MainActivity.itemFor(Intent(AlarmScheduler.ACTION_RECORD).putExtra(AlarmScheduler.EXTRA_ITEM_ID, ITEM)))
        assertNull(MainActivity.itemFor(null))
    }

    @Test
    fun `an Inbox card another device accepted opens the Item it made on the 할 일 tab, before this device has it`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        runBlocking(Dispatchers.IO) { graph.db.cache().put(CachedRow("suggestion", FIRST, 1, suggestion(FIRST, title = "과제 2"))) }
        compose.waitUntil(10_000) { badge() == "1" }
        graph.inbox.dismiss(FIRST)
        compose.waitUntil(10_000) { runBlocking(Dispatchers.IO) { graph.store.nextBatch() }.isNotEmpty() }
        runBlocking(Dispatchers.IO) {
            val dismiss = graph.store.nextBatch().single().mutationId
            graph.store.onResults(
                listOf(MutationResult(dismiss, MutationOutcome.CONFLICT, appliedFields = emptyList(), conflictedFields = listOf("state"))),
            )
            graph.db.cache().put(CachedRow("suggestion", FIRST, 2, suggestion(FIRST, title = "과제 2", state = "accepted", createdItem = ITEM)))
        }
        tab(R.string.tab_inbox)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(compose.activity.getString(R.string.inbox_open_item)).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText(compose.activity.getString(R.string.inbox_open_item)).performScrollTo().performClick()

        agendaTab().assertIsSelected()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(compose.activity.getString(R.string.item_missing)).fetchSemanticsNodes().isNotEmpty() }
        runBlocking(Dispatchers.IO) { graph.db.cache().put(CachedRow("item", ITEM, 3, ITEM_ROW)) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }
    }

    /** #117 decision 8 through onNewIntent, as a notification tapped while the app runs; an Item not here says so. */
    @Test
    fun `a reminder tapped while the app runs opens the 할 일 tab, and an item this device lacks says so until Back`() {
        val watchdog = Thread {
            try {
                Thread.sleep(45_000)
                for ((t, stack) in Thread.getAllStackTraces()) println("HANGDUMP ${t.name}\n" + stack.joinToString("\n") { "HANGDUMP   at $it" })
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        val graph = (compose.activity.application as CampusLifeApplication).graph
        println("HANGSTEP onNewIntent")

        compose.runOnUiThread { compose.activity.onNewIntent(showItem(ITEM)) }
        println("HANGSTEP waitForIdle")
        compose.waitForIdle()

        println("HANGSTEP shown")
        assertEquals(MainActivity.Destination.AGENDA, compose.activity.shown)
        println("HANGSTEP tab")
        agendaTab().assertIsSelected()
        assertEquals(ITEM, graph.agenda.openItem.value)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(compose.activity.getString(R.string.item_missing)).fetchSemanticsNodes().isNotEmpty() }
        println("HANGSTEP back")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        println("HANGSTEP afterBack")
        compose.waitForIdle()
        assertNull(graph.agenda.openItem.value)
        agendaTab().assertIsSelected()
        watchdog.interrupt()
    }

    /** The "할 일" tab: a task's kind on the Item screen has the same name. */
    private fun agendaTab() = compose.onNode(hasText(compose.activity.getString(R.string.tab_agenda)) and isSelectable())

    private fun showItem(id: String): Intent = Intent(AlarmScheduler.ACTION_SHOW_ITEM).putExtra(AlarmScheduler.EXTRA_ITEM_ID, id)

    private fun badge(): String? = compose.onAllNodesWithTag(INBOX_BADGE, useUnmergedTree = true).fetchSemanticsNodes()
        .singleOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun suggestion(id: String, title: String = "메모", evidence: String = "[]", state: String = "open", createdItem: String? = null) =
        """{"id":"$id","source_artifact_id":"7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d","action":"create_item",""" +
            """"proposed":{"kind":"note","title":"$title","fields":{}},"evidence":$evidence,""" +
            """"fingerprint":"2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae","state":"$state"""" +
            createdItem?.let { ""","created_item_id":"$it"""" }.orEmpty() + "}"

    private companion object {
        const val FIRST = "00000001-0000-4000-8000-000000000001"
        const val SECOND = "00000002-0000-4000-8000-000000000002"
        const val CAPTURE = "00000003-0000-4000-8000-000000000003"
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val ITEM_ROW = """{"id":"$ITEM","kind":"task","schema_version":1,"title":"보고서","fields":{"progress":"planned"},"rev":1}"""
        val RENDITION = "31".repeat(32)
        const val CAPTURE_ROW = """{"id":"$CAPTURE","device_id":"5d1e7a2c-0b3f-4c6d-8e9a-1b2c3d4e5f60",""" +
            """"created_at":"2026-03-02T00:00:00.000Z","origin":{"type":"manual"},"user_note":"칠판 사진"}"""
    }
}
