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
import campuslife.android.data.HubCopies
import campuslife.android.data.SyncMeta
import campuslife.android.data.SyncStore
import campuslife.android.data.UserData
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.EntityName
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import campuslife.wire.wireJson
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
    private lateinit var sync: SyncStore
    private lateinit var model: AgendaModel

    @Before
    fun open() {
        store = ModelStore(
            Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path).allowMainThreadQueries().build(),
        )
        sync = SyncStore(store.db, BlobFiles(File(folder.root, "blobs")), clock, HubCopies(folder.newFolder(), clock))
        store.db.syncMeta().put(SyncMeta(hubId = HUB, epoch = EPOCH, cursor = 0))
        model = AgendaModel(UserData(store.db), clock, store.scope())
        val row = Json.parseToJsonElement(
            """{"id":"$TASK","kind":"task","schema_version":1,"title":"보고서","due_at":"2026-03-05T01:00:00.000Z",""" +
                """"fields":{"progress":"planned"},"rev":1}""",
        ) as JsonObject
        sync.beginPull()
        sync.applyPage(ChangesPage(hubId = HUB, epoch = EPOCH, changes = listOf(Change(EntityName.ITEM, TASK, 1, false, row)), nextSince = 1, hasMore = false))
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
        val done = Json.parseToJsonElement(
            """{"id":"$DONE","kind":"task","schema_version":1,"title":"발표","due_at":"2026-03-05T01:00:00.000Z",""" +
                """"fields":{"progress":"completed"},"rev":2}""",
        ) as JsonObject
        sync.beginPull()
        sync.applyPage(ChangesPage(hubId = HUB, epoch = EPOCH, changes = listOf(Change(EntityName.ITEM, DONE, 2, false, done)), nextSince = 2, hasMore = false))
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

    private fun sentPatches(): List<Patch> = sync.nextBatch().map { wireJson.decodeFromString(MutationSerializer, it.body) as Patch }

    private companion object {
        const val HUB = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val EPOCH = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
        const val PROGRESS = "fields.progress"
        const val TASK = "00000000-0000-4000-8000-0000000000a1"
        const val DONE = "00000000-0000-4000-8000-0000000000a2"
        const val TIMEOUT = 10_000L
    }
}
