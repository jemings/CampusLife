package campuslife.android.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.core.app.ActivityOptionsCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Excerpt
import campuslife.android.data.Excerpts
import campuslife.android.data.MaterialShelf
import campuslife.android.data.Review
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.CloudPolicy
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.Material
import campuslife.wire.wireJson
import java.io.File
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * What an Inbox card's evidence reaches (#76 PR3): the excerpt of a web snapshot's text, and a cited PDF page opened in
 * the Inbox tab through the materials model, Back returning to the card where it was.
 */
@RunWith(AndroidJUnit4::class)
class InboxEvidenceTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ModelStore
    private lateinit var file: File
    private val asked = mutableListOf<Pair<String, Boolean>>()
    private val saved = mutableListOf<Pair<File, Uri>>()
    private val excerptsAsked = mutableListOf<Excerpts.Ask>()
    private var excerpt: Flow<Excerpt> = flowOf(Excerpt.None)
    private lateinit var citations: MaterialsModel

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        file = folder.newFile("copy.pdf").apply { writeText("%PDF-1.7") }
        citations = MaterialsModel(
            MutableStateFlow(listOf(LECTURE)),
            { sha256, large ->
                asked += sha256 to large
                flowOf(Opened.Ready(file))
            },
            { from, to -> saved += from to to },
            {},
            store.scope(),
        )
    }

    @After
    fun close() = store.close()

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private val viewer: MaterialViewer = { viewing, modifier ->
        Column(modifier) {
            Text("viewer ${viewing.file.name} at ${viewing.page}")
            Button(onClick = viewing.onSave) { Text("save from the viewer") }
        }
    }

    private fun sources() = EvidenceSources(
        citations,
        excerpt = { ask ->
            excerptsAsked += ask
            excerpt
        },
        onPair = {},
        onSettings = {},
        viewer = viewer,
    )

    private fun snapshotLine() = text(R.string.inbox_snapshot, "https://example.invalid/notice?p=1", "text/html", "2026-03-02 10:00")

    @Test
    fun `a web snapshot's excerpt shows under its card, below what the snapshot says of the fetch`() {
        excerpt = flowOf(Excerpt.Coming, Excerpt.Shown("신청은 3월 16일까지입니다.", cut = false))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxList(shownOf(web), NoActions, sources = sources()) }

        compose.onNodeWithText(snapshotLine()).assertIsDisplayed()
        compose.onNodeWithText("신청은 3월 16일까지입니다.").assertIsDisplayed()
        assertEquals(listOf(Excerpts.Ask(SNAPSHOT, null)), excerptsAsked)
    }

    @Test
    fun `an excerpt cut at the cap says so`() {
        excerpt = flowOf(Excerpt.Shown("신청은 3월", cut = true))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxList(shownOf(web), NoActions, sources = sources()) }

        compose.onNodeWithText("신청은 3월…").assertIsDisplayed()
    }

    @Test
    fun `a doc_path on a snapshot asks for its block, and one on another document asks for no excerpt`() {
        excerpt = flowOf(Excerpt.Shown("제출 서류는 성적증명서입니다.", cut = false))
        val cited = suggestion(
            """[{"v":1,"kind":"doc_path","blob":"$SNAPSHOT","heading_path":["제출 서류"],"block_index":1},
                {"v":1,"kind":"doc_path","blob":"$OTHER","heading_path":["제출 서류"],"block_index":1}]""",
        )
        compose.setContent { InboxList(shownOf(cited), NoActions, sources = sources()) }

        compose.onNodeWithText("제출 서류는 성적증명서입니다.").assertIsDisplayed()
        compose.onNodeWithText(snapshotLine()).assertIsDisplayed()
        assertEquals(listOf(Excerpts.Ask(SNAPSHOT, Locator.DocPath(1, SNAPSHOT, listOf("제출 서류"), 1))), excerptsAsked)
    }

    @Test
    fun `an excerpt that cannot come keeps the fetch line and says why in one line`() {
        excerpt = flowOf(Excerpt.Unavailable(Reason.OFFLINE))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxList(shownOf(web), NoActions, sources = sources()) }

        compose.onNodeWithText(snapshotLine()).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_excerpt_unavailable, text(R.string.materials_reason_offline))).assertIsDisplayed()
    }

    @Test
    fun `a large excerpt is not fetched and says so`() {
        excerpt = flowOf(Excerpt.Large)
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxList(shownOf(web), NoActions, sources = sources()) }

        compose.onNodeWithText(text(R.string.inbox_excerpt_large)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_large_fetch)).assertDoesNotExist()
    }

    @Test
    fun `only a pdf_page offers to open`() {
        val cited = suggestion(
            """[{"v":1,"kind":"slide","blob":"$RENDITION","slide":3},{"v":1,"kind":"document","blob":"$RENDITION"},
                {"v":1,"kind":"doc_path","blob":"$OTHER","heading_path":[],"block_index":0},
                {"v":1,"kind":"pdf_page","blob":"$RENDITION","page":7}]""",
        )
        compose.setContent { InboxList(shownOf(cited), NoActions, sources = sources()) }

        compose.onAllNodesWithText(text(R.string.inbox_open_page)).assertCountEquals(1)
        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 7)).assertIsDisplayed()
    }

    @Test
    fun `a pdf_page opens its Blob at its page in the Inbox, and Back returns to the card where it was`() {
        val cited = suggestion("""[{"v":1,"kind":"pdf_page","blob":"$RENDITION","page":7}]""", "근거 있는 제안")
        val shown = shownOf(*((1..30).map { suggestion("[]", "제안 $it") } + cited).toTypedArray())
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            InboxList(shown, NoActions, sources = sources())
        }
        compose.onNodeWithTag(INBOX_LIST).performScrollToKey(cardKey(idOf(cited)))

        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 7)).performClick()

        compose.onNodeWithText("viewer copy.pdf at 6").assertIsDisplayed()
        compose.onNodeWithText("과제.doc").assertIsDisplayed()
        compose.onNodeWithTag(INBOX_LIST).assertDoesNotExist()
        assertEquals(listOf(RENDITION to false), asked)

        compose.runOnIdle { back!!.onBackPressed() }

        compose.onNodeWithText("근거 있는 제안").assertIsDisplayed()
        compose.onNodeWithText("viewer copy.pdf at 6").assertDoesNotExist()
        assertEquals(null, citations.session.value)
    }

    @Test
    fun `saving from a cited page in the Inbox asks where, and writes the cited Blob`() {
        val registry = Answering(TARGET)
        val inbox = InboxModel(Review(store.db, ZoneId.of("Asia/Seoul")), store.scope())
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                InboxScreen(inbox, sources = sources())
            }
        }
        compose.runOnIdle { citations.cite(CitedPage(RENDITION, 0), "과제.doc") }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("save from the viewer").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText("save from the viewer").performClick()

        compose.waitUntil(5_000) { saved.isNotEmpty() }
        assertEquals(listOf(SaveAs.Request("과제.pdf", Material.PDF)), registry.asked)
        assertEquals(listOf(file to TARGET), saved)
        assertTrue(asked.all { it.first == RENDITION })
    }

    private var made = 0
    private var rev = 0L

    /** A suggestion as the Hub sends one, citing [evidence]. */
    private fun suggestion(evidence: String, title: String = "공지"): String =
        """{"id":"${"%08x-0000-4000-8000-%012x".format(++made, made)}","source_artifact_id":"$ARTIFACT","action":"create_item",
            "proposed":{"kind":"note","title":"$title","fields":{}},"evidence":$evidence,"fingerprint":"$SNAPSHOT","state":"open"}"""

    private fun idOf(row: String): String = Regex("\"id\":\"([^\"]+)\"").find(row)!!.groupValues[1]

    /** [suggestions] as the Inbox shows them: cached with the web_snapshot Artifact of [SNAPSHOT], and read by Review. */
    private fun shownOf(vararg suggestions: String): Review.Shown {
        store.db.cache().put(CachedRow("artifact", SNAPSHOT_ARTIFACT, ++rev, SNAPSHOT_ROW))
        for (row in suggestions) store.db.cache().put(CachedRow("suggestion", idOf(row), ++rev, row))
        return runBlocking { Review(store.db, ZoneId.of("Asia/Seoul")).observe().first() }
    }

    private object NoActions : InboxActions {
        override fun accept(suggestionId: String, changes: Map<Cell, CellValue>, onQueued: (Boolean) -> Unit) = Unit

        override fun dismiss(suggestionId: String) = Unit

        override fun makeItem(captureId: String, title: String, kind: ItemKind) = Unit
    }

    /** The system's "save as", answered at once with [where]. */
    private class Answering(private val where: Uri) : ActivityResultRegistry() {
        val asked = mutableListOf<Any?>()

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            asked += input
            dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(where))
        }
    }

    private companion object {
        const val SNAPSHOT = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
        val OTHER = "12".repeat(32)
        val RENDITION = "31".repeat(32)
        const val ARTIFACT = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
        const val SNAPSHOT_ARTIFACT = "7c9e6679-7425-40de-944b-e07fc1f90ae7"

        /** The web_snapshot Artifact whose content is [SNAPSHOT], as the Hub sends it. */
        const val SNAPSHOT_ROW = """{"id":"$SNAPSHOT_ARTIFACT","artifact_type":"web_snapshot","subject_ref":"capture:0f8fad5b-d9cb-469f-a165-70867728950e",
            "job_key":"$SNAPSHOT","pipeline_version":"1","input_hashes":[],"content_blob":"$SNAPSHOT","created_at":"2026-03-02T01:00:00.000Z",
            "fetched":{"final_url":"https://example.invalid/notice?p=1","media_type":"text/html"}}"""
        val TARGET: Uri = Uri.parse("content://campuslife.test/documents/saved")

        /** A lecture file whose current rendition is [RENDITION]. */
        val LECTURE = MaterialShelf.Entry(
            Attachment(
                id = "00000000-0000-4000-8000-000000000022",
                captureId = "00000000-0000-4000-8000-000000000011",
                blobSha256 = OTHER,
                role = AttachmentRole.FILE,
                originalFilename = "과제.doc",
                detectedMime = "application/msword",
                cloudPolicy = CloudPolicy.LOCAL_ONLY,
            ),
            null,
            Material.Rendition(
                campuslife.wire.Artifact.read(
                    wireJson.parseToJsonElement(
                        """{"id": "00000000-0000-4000-8000-000000000031", "artifact_type": "rendition", "subject_ref": "blob:$OTHER",
                           "job_key": "${"33".repeat(32)}", "pipeline_version": "libreoffice-1_24.2", "input_hashes": ["$OTHER"],
                           "content_blob": "$RENDITION", "created_at": "2026-03-02T01:00:00.000Z"}""",
                    ) as kotlinx.serialization.json.JsonObject,
                ),
            ),
        )
    }
}
