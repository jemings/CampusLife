package campuslife.android

import android.app.AlarmManager
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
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
import campuslife.android.ui.CREATE_SCREEN
import campuslife.android.ui.INBOX_BADGE
import campuslife.android.ui.INBOX_LIST
import campuslife.android.ui.ITEM_SCREEN
import campuslife.android.ui.MaterialsModel
import campuslife.android.ui.cardKey
import campuslife.wire.ChangesPage
import campuslife.wire.Material
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    fun `the app opens on home`() {
        assertEquals(MainActivity.Destination.HOME, compose.activity.shown)
        compose.place(MainActivity.Destination.HOME).assertIsSelected()
        compose.onNodeWithText(compose.activity.getString(R.string.home_quick)).assertExists()
    }

    @Test
    fun `opening the app plans the alarms, off the main thread`() {
        val alarms = compose.activity.getSystemService(AlarmManager::class.java)

        compose.waitUntil(10_000) { shadowOf(alarms).scheduledAlarms.isNotEmpty() }
    }

    @Test
    fun `the record tab's photo opens the camera on the capture tab`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph

        compose.runOnUiThread { compose.activity.takePhoto() }
        compose.waitForIdle()

        assertTrue(graph.capture.camera.value)
        compose.place(MainActivity.Destination.CAPTURE).assertIsSelected()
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

    /** Goes to the destination named [name], in the bar or under "더보기". */
    private fun tab(name: Int) {
        val destination = MainActivity.Destination.entries.first { it.label == name }
        compose.goTo(destination)
        compose.waitForIdle()
        assertEquals(destination, compose.activity.shown)
    }

    @Test
    fun `a pre-class notification opens the recording tab`() {
        assertEquals(MainActivity.Destination.RECORD, MainActivity.tabFor(Intent(AlarmScheduler.ACTION_RECORD)))
        assertEquals(MainActivity.Destination.HOME, MainActivity.tabFor(Intent(Intent.ACTION_MAIN)))
        assertEquals(MainActivity.Destination.HOME, MainActivity.tabFor(null))
    }

    @Test
    fun `the Inbox tab's badge is how many cards and captures wait on the user`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        compose.onNodeWithText(compose.activity.getString(R.string.tab_inbox)).assertExists()
        runBlocking(Dispatchers.IO) {
            for ((n, id) in listOf(FIRST, SECOND).withIndex()) {
                graph.db.cache().put(CachedRow("suggestion", id, n + 1L, suggestion(id)))
            }
            graph.db.cache().put(CachedRow("capture", CAPTURE, 3, CAPTURE_ROW))
        }

        compose.waitUntil(10_000) { badge() == "3" }
        graph.inbox.dismiss(FIRST)
        compose.waitUntil(10_000) { badge() == "2" }
    }

    @Test
    fun `Back from a cited page left open across a tab switch returns to its card`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        val ids = (1..31).map { "%08x-0000-4000-8000-%012x".format(it, it) }
        runBlocking(Dispatchers.IO) {
            // The Inbox shows the greatest rev first: the cited card, cached first, is the last.
            for ((n, id) in ids.withIndex()) {
                val cited = n == 0
                val row = suggestion(
                    id,
                    title = if (cited) "근거 있는 제안" else "제안 $n",
                    evidence = if (cited) """[{"v":1,"kind":"pdf_page","blob":"$RENDITION","page":7}]""" else "[]",
                )
                graph.db.cache().put(CachedRow("suggestion", id, n + 1L, row))
            }
        }
        tab(R.string.tab_inbox)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(INBOX_LIST).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("근거 있는 제안").assertDoesNotExist()
        compose.onNodeWithTag(INBOX_LIST).performScrollToKey(cardKey(ids.first()))
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.inbox_open_page_named, 7)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(INBOX_LIST).fetchSemanticsNodes().isEmpty() }

        tab(R.string.tab_settings)
        tab(R.string.tab_inbox)
        compose.waitUntil(10_000) { graph.citations.evidence.material.value != null }
        compose.onNodeWithTag(INBOX_LIST).assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

        compose.waitUntil(10_000) { compose.onAllNodesWithTag(INBOX_LIST).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("근거 있는 제안").assertIsDisplayed()
    }

    @Test
    fun `a cited rendition page opens named after the file it was made from, as a PDF`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        val id = "%08x-0000-4000-8000-%012x".format(40, 40)
        val docx = "12".repeat(32)
        val attachment = "00000000-0000-4000-8000-000000000022"
        val rendition = "00000000-0000-4000-8000-000000000031"
        runBlocking(Dispatchers.IO) {
            graph.db.cache().put(
                CachedRow(
                    "attachment",
                    attachment,
                    1,
                    """{"id":"$attachment","capture_id":"$CAPTURE","blob_sha256":"$docx","role":"file",""" +
                        """"cloud_policy":"local_only","original_filename":"과제.docx"}""",
                ),
            )
            graph.db.cache().put(
                CachedRow(
                    "artifact",
                    rendition,
                    2,
                    """{"id":"$rendition","artifact_type":"rendition","subject_ref":"blob:$docx","job_key":"${"33".repeat(32)}",""" +
                        """"pipeline_version":"libreoffice-1_24.2","input_hashes":["$docx"],"content_blob":"$RENDITION",""" +
                        """"created_at":"2026-03-02T01:00:00.000Z"}""",
                ),
            )
            graph.db.cache().put(
                CachedRow(
                    "suggestion",
                    id,
                    3,
                    suggestion(id, title = "근거 있는 제안", evidence = """[{"v":1,"kind":"pdf_page","blob":"$RENDITION","page":7}]"""),
                ),
            )
        }
        tab(R.string.tab_inbox)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(INBOX_LIST).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.inbox_open_page_named, 7)).performClick()
        compose.waitUntil(10_000) { graph.citations.evidence.material.value != null }

        assertEquals(MaterialsModel.Subject.Cited(RENDITION, "과제.docx", Material.PDF), graph.citations.evidence.material.value!!.subject)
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

    /**
     * #117 decision 8 through onNewIntent, as a notification tapped while the app runs; an Item not here says so.
     * onNewIntent sets the activity's intent, and ActivityScenario finds its activity by the intent it launched: the
     * rule's close waited for it until the job's 30 minutes ran out. The launched intent goes back before the rule ends.
     */
    @Test
    fun `a reminder tapped while the app runs opens the 할 일 tab, and an item this device lacks says so until Back`() {
        val activity = compose.activity
        val launched = activity.intent
        val graph = (activity.application as CampusLifeApplication).graph
        try {
            compose.runOnUiThread { activity.onNewIntent(showItem(ITEM)) }
            compose.waitForIdle()

            assertEquals(MainActivity.Destination.AGENDA, activity.shown)
            agendaTab().assertIsSelected()
            assertEquals(ITEM, graph.agenda.openItem.value)
            compose.waitUntil(10_000) { compose.onAllNodesWithText(activity.getString(R.string.item_missing)).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
            assertNull(graph.agenda.openItem.value)
            agendaTab().assertIsSelected()
        } finally {
            compose.runOnUiThread { activity.intent = launched }
        }
    }

    /**
     * #117 PR2 review: a screen turned or folded is made again, and "되돌리기" stays with the check it follows. Before PR3
     * the tab's screen forgot it as the old activity's screen went away, so a turn took it.
     */
    @Test
    fun `되돌리기 stays when the screen is made again on the 할 일 tab`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        runBlocking(Dispatchers.IO) { graph.db.cache().put(CachedRow("item", ITEM, 1, ITEM_ROW)) }
        agendaTab().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.agenda_check_named, "보고서")).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(compose.activity.getString(R.string.agenda_undo)).fetchSemanticsNodes().isNotEmpty() }

        compose.activityRule.scenario.recreate()
        compose.waitForIdle()

        assertEquals(MainActivity.Destination.AGENDA, compose.activity.shown)
        assertEquals(ITEM, graph.agenda.lastCheck.value?.itemId)
        compose.onNodeWithText(compose.activity.getString(R.string.agenda_undo)).assertExists()
    }

    /** #117 decision 4: "되돌리기" is "right after" a check on this tab; choosing another tab ends it. */
    @Test
    fun `choosing another tab ends 되돌리기`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        runBlocking(Dispatchers.IO) { graph.db.cache().put(CachedRow("item", ITEM, 1, ITEM_ROW)) }
        agendaTab().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.agenda_check_named, "보고서")).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(compose.activity.getString(R.string.agenda_undo)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(ITEM, graph.agenda.lastCheck.value?.itemId)

        tab(R.string.tab_settings)
        compose.waitForIdle()

        assertNull(graph.agenda.lastCheck.value)
    }

    /** #236 decision 6: as after a check; a screen made again keeps it. */
    @Test
    fun `the cards just made of a note can be taken back on this destination alone`() {
        val app = compose.activity.application as CampusLifeApplication
        val lectures = app.graph.lectures
        runBlocking(Dispatchers.IO) {
            LectureRows.put(app)
            app.graph.store.knowHub(HUB, EPOCH)
            app.graph.store.beginPull()
            app.graph.store.applyPage(ChangesPage(HUB, EPOCH, emptyList(), nextSince = 1, hasMore = false))
        }
        tab(R.string.tab_lectures)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(LectureRows.TITLE).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(LectureRows.TITLE).performClick()
        compose.waitUntil(10_000) { lectures.making.shown.value?.cards?.left == 1 }
        lectures.making.make()
        val undo = compose.activity.getString(R.string.agenda_undo)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(undo).fetchSemanticsNodes().isNotEmpty() }

        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        compose.onNodeWithText(undo).assertExists()

        tab(R.string.tab_settings)
        compose.waitForIdle()

        assertNull(lectures.making.state.value.undo)
        lectures.leave()
    }

    /**
     * #117 PR4 first task 2: what is typed on the 할 일 tab, a due time on the Item screen or the create form, is the
     * tab's edit state. A screen made again, as turned or folded, keeps it.
     */
    @Test
    fun `what is typed on the 할 일 tab stays when the screen is made again`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        runBlocking(Dispatchers.IO) { graph.db.cache().put(CachedRow("item", ITEM, 1, ITEM_ROW)) }
        agendaTab().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }
        typeOnItem(graph)

        compose.activityRule.scenario.recreate()
        compose.waitForIdle()

        assertEquals(MainActivity.Destination.AGENDA, compose.activity.shown)
        assertEquals("2026-03-05", graph.agenda.editor.due.value?.date)

        typeOnForm(graph)

        compose.activityRule.scenario.recreate()
        compose.waitForIdle()

        assertEquals("과제 제출", graph.agenda.creator.form.value?.draft?.title)
        compose.onNodeWithText("과제 제출").assertExists()
    }

    /** #117 PR4 first task 2: choosing another tab ends what was typed on the 할 일 tab, as it ends 되돌리기. */
    @Test
    fun `choosing another tab ends what was typed on the 할 일 tab`() {
        val graph = (compose.activity.application as CampusLifeApplication).graph
        runBlocking(Dispatchers.IO) { graph.db.cache().put(CachedRow("item", ITEM, 1, ITEM_ROW)) }
        agendaTab().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }
        typeOnItem(graph)

        tab(R.string.tab_settings)
        compose.waitForIdle()

        assertNull(graph.agenda.editor.due.value)
        assertNull(graph.agenda.editor.reminder.value)

        agendaTab().performClick()
        typeOnForm(graph)

        tab(R.string.tab_settings)
        compose.waitForIdle()

        assertNull(graph.agenda.creator.form.value)
    }

    /**
     * Fix 1 row 1 (decision 8): a reminder's notification tapped while the create form is open shows the Item it names.
     * One form at a time: opening the Item ends the create form.
     */
    @Test
    fun `a reminder tapped while the create form is open shows its Item, and the form ends`() {
        val activity = compose.activity
        val launched = activity.intent
        val graph = (activity.application as CampusLifeApplication).graph
        runBlocking(Dispatchers.IO) { graph.db.cache().put(CachedRow("item", ITEM, 1, ITEM_ROW)) }
        try {
            agendaTab().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle {
                graph.agenda.creator.start()
                graph.agenda.creator.type { it.copy(title = "과제 제출") }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag(CREATE_SCREEN).fetchSemanticsNodes().isNotEmpty() }

            compose.runOnUiThread { activity.onNewIntent(showItem(ITEM)) }
            compose.waitForIdle()

            assertEquals(ITEM, graph.agenda.openItem.value)
            assertNull(graph.agenda.creator.form.value)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag(ITEM_SCREEN).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(CREATE_SCREEN).assertDoesNotExist()
            compose.onNodeWithText("보고서").assertExists()
        } finally {
            compose.runOnUiThread { activity.intent = launched }
        }
    }

    /** Opens [ITEM] and types a due time and a reminder for it. */
    private fun typeOnItem(graph: AppGraph) {
        val view = runBlocking { withTimeout(10_000) { graph.agenda.items.filterNotNull().first { items -> items.any { it.id == ITEM } } } }.first { it.id == ITEM }
        compose.runOnIdle {
            graph.agenda.open(ITEM)
            graph.agenda.editor.startDue(view)
            graph.agenda.editor.typeDue("2026-03-05", "11:00")
            graph.agenda.editor.typeReminder(ITEM, "2026-03-05", "08:00")
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(ITEM_SCREEN).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Types a title into the create form, which shows. */
    private fun typeOnForm(graph: AppGraph) {
        compose.runOnIdle {
            graph.agenda.creator.start()
            graph.agenda.creator.type { it.copy(title = "과제 제출") }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("과제 제출").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun agendaTab() = compose.place(MainActivity.Destination.AGENDA)

    private fun showItem(id: String): Intent = Intent(AlarmScheduler.ACTION_SHOW_ITEM).putExtra(AlarmScheduler.EXTRA_ITEM_ID, id)

    private fun badge(): String? = compose.onAllNodesWithTag(INBOX_BADGE, useUnmergedTree = true).fetchSemanticsNodes()
        .singleOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun suggestion(id: String, title: String = "메모", evidence: String = "[]", state: String = "open", createdItem: String? = null) =
        """{"id":"$id","source_artifact_id":"7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d","action":"create_item",""" +
            """"proposed":{"kind":"note","title":"$title","fields":{}},"evidence":$evidence,""" +
            """"fingerprint":"2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae","state":"$state"""" +
            createdItem?.let { ""","created_item_id":"$it"""" }.orEmpty() + "}"

    private companion object {
        const val HUB = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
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
