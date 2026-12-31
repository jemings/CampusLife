package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Captures
import campuslife.android.data.Review
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.hold
import campuslife.android.data.ownerOf
import campuslife.wire.ItemKind
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Patch
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The "할 일" tab as drawn over its real model (#117 review): a tap on the screen reaches the model and the Outbox. */
@RunWith(AndroidJUnit4::class)
class AgendaTabTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Wednesday 2026-03-04 10:00 in Seoul. */
    private val clock = Clock.fixed(Instant.parse("2026-03-04T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var store: ModelStore
    private lateinit var model: AgendaModel

    @Before
    fun open() {
        store = ModelStore(
            Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path).allowMainThreadQueries().build(),
        )
        model = AgendaModel(UserData(store.db), clock, store.scope())
        store.db.hold(
            """{"id":"$TASK","kind":"task","schema_version":1,"title":"보고서","due_at":"2026-03-05T01:00:00.000Z",""" +
                """"fields":{"progress":"planned"},"rev":1}""",
        )
    }

    @After
    fun close() = store.close()

    @Test
    fun `a check on the screen sends completed over the shown value and offers 되돌리기, which sends it back`() {
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithContentDescription(context.getString(R.string.agenda_check_named, "보고서")).performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("planned")), JsonPrimitive("completed"))), sentPatches().single().set)
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(context.getString(R.string.agenda_undo)).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText(context.getString(R.string.agenda_undo)).performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 2 }
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("completed")), JsonPrimitive("planned"))), sentPatches().last().set)
    }

    /** #117 PR2 review: the screen's uncheck reaches the model, which sends planned over the completed shown. */
    @Test
    fun `unchecking a completed row on the screen sends planned over completed and offers no 되돌리기`() {
        store.db.hold(
            """{"id":"$DONE","kind":"task","schema_version":1,"title":"발표","due_at":"2026-03-05T01:00:00.000Z",""" +
                """"fields":{"progress":"completed"},"rev":2}""",
        )
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText("발표").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithContentDescription(context.getString(R.string.agenda_check_named, "발표")).performClick()

        compose.waitUntil(TIMEOUT) { sentPatches().size == 1 }
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("completed")), JsonPrimitive("planned"))), sentPatches().single().set)
        assertEquals(DONE, sentPatches().single().id)
        compose.onNodeWithText(context.getString(R.string.agenda_undo)).assertDoesNotExist()
    }

    @Test
    fun `a row pressed on the screen opens its Item through the model`() {
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText("보고서").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText("보고서").performClick()

        compose.waitUntil(TIMEOUT) { model.openItem.value == TASK }
        compose.onNodeWithTag(ITEM_SCREEN).assertExists()
    }

    /** The Capture has left the Inbox as the Item was made, and no other screen shows what it says (#311). */
    @Test
    fun `what was made of a Capture is read after it is checked, and unchecked where it is found`() {
        val owner = ownerOf(store.db)
        val capture = Captures(owner, BlobFiles(File(folder.root, "blobs")), clock)
            .capture(Origin(OriginType.SHARE), emptyList(), url = "https://example.invalid/club", userNote = "동아리 모집은 3월 9일까지")
        Review(owner, BlobFiles(File(folder.root, "blobs"))).makeItem(capture, "동아리", ItemKind.OPPORTUNITY)
        compose.setContent { AgendaScreen(ONE_PANE, model) }
        fun waitFor(text: String) = compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        waitFor("동아리")

        compose.onNodeWithContentDescription(context.getString(R.string.agenda_check_named, "동아리")).performClick()
        waitFor("완료 1개 펼치기")
        compose.onNodeWithText("동아리").assertDoesNotExist()
        compose.onNodeWithText("완료 1개 펼치기").performClick()
        compose.onNodeWithText("동아리").performClick()
        compose.onNodeWithText("3월 9일까지", substring = true).assertExists()
        compose.onNodeWithText("https://example.invalid/club", substring = true).assertExists()

        // Back at the list, what was unfolded still is.
        compose.runOnUiThread { model.close() }
        waitFor("완료 1개 접기")
        compose.onNodeWithContentDescription(context.getString(R.string.agenda_check_named, "동아리")).performClick()
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText("완료 1개 접기").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("동아리").assertExists()
    }

    private fun sentPatches(): List<Patch> = store.db.applied().map { it as Patch }

    private companion object {
        const val PROGRESS = "fields.progress"
        const val TASK = "00000000-0000-4000-8000-0000000000a1"
        const val DONE = "00000000-0000-4000-8000-0000000000a2"
        const val TIMEOUT = 10_000L
    }
}
