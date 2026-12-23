package campuslife.android.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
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
import campuslife.android.data.ExcerptSource
import campuslife.android.data.Excerpts
import campuslife.android.data.FeedRead
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialShelf
import campuslife.android.data.Review
import campuslife.android.data.UserData
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.wire.Locator
import campuslife.wire.Material
import java.io.File
import java.time.ZoneId
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
    private val largeAsked = mutableListOf<Boolean>()

    /** The answers to the excerpts asked, in turn; the last answers every ask after it. */
    private var answers: List<Flow<Excerpt>> = listOf(flowOf(Excerpt.None))
    private var kept: Excerpt? = null
    private lateinit var citations: MaterialsModel
    private lateinit var cited: CitedEvidence

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        file = folder.newFile("copy.pdf").apply { writeText("%PDF-1.7") }
        val fetch = { sha256: String, large: Boolean ->
            asked += sha256 to large
            flowOf(Opened.Ready(file))
        }
        citations = MaterialsModel(
            MutableStateFlow(emptyList()),
            fetch,
            { from, to -> saved += from to to },
            {},
            store.scope(),
            MaterialShelf(store.db)::named,
            { flowOf(true) },
            MutableStateFlow(0),
        )
        val player = LecturesRig(store.db, folder.root).onePlayer(store.scope())
        val rows = Lectures(store.db, UserData(store.db), MutableStateFlow(FeedRead.WHOLE))
        cited = CitedEvidence(rows, fetch, MaterialShelf(store.db)::named, citations, player, MutableStateFlow(0), store.scope())
        // The file cited pages are named after: a document and its rendition, as the Hub sends them.
        store.db.cache().put(CachedRow("attachment", LECTURE, ++rev, LECTURE_ROW))
        store.db.cache().put(CachedRow("artifact", LECTURE_RENDITION, ++rev, LECTURE_RENDITION_ROW))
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

    private fun sources(onPair: () -> Unit = {}, onSettings: () -> Unit = {}) = EvidenceSources(
        cited,
        object : ExcerptSource {
            override fun kept(ask: Excerpts.Ask): Excerpt? = this@InboxEvidenceTest.kept

            override fun of(ask: Excerpts.Ask, large: Boolean): Flow<Excerpt> {
                excerptsAsked += ask
                largeAsked += large
                return answers[minOf(excerptsAsked.lastIndex, answers.lastIndex)]
            }
        },
        onPair = onPair,
        onSettings = onSettings,
        viewer = viewer,
    )

    private fun snapshotLine() = text(R.string.inbox_snapshot, "https://example.invalid/notice?p=1", "text/html", "2026-03-02 10:00")

    @Test
    fun `a web snapshot's excerpt shows under its card, below what the snapshot says of the fetch`() {
        answers = listOf(flowOf(Excerpt.Coming, Excerpt.Shown("신청은 3월 16일까지입니다.", cut = false)))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources()) }

        compose.onNodeWithText(snapshotLine()).assertIsDisplayed()
        compose.onNodeWithText("신청은 3월 16일까지입니다.").assertIsDisplayed()
        assertEquals(listOf(Excerpts.Ask(SNAPSHOT, EXTRACTION, null)), excerptsAsked)
    }

    @Test
    fun `an excerpt cut at the cap says so`() {
        answers = listOf(flowOf(Excerpt.Shown("신청은 3월", cut = true)))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources()) }

        compose.onNodeWithText("신청은 3월…").assertIsDisplayed()
    }

    @Test
    fun `a doc_path on a snapshot asks for its block, and one on another document asks for no excerpt`() {
        answers = listOf(flowOf(Excerpt.Shown("제출 서류는 성적증명서입니다.", cut = false)))
        val cited = suggestion(
            """[{"v":1,"kind":"doc_path","blob":"$SNAPSHOT","heading_path":["제출 서류"],"block_index":1},
                {"v":1,"kind":"doc_path","blob":"$OTHER","heading_path":["제출 서류"],"block_index":1}]""",
        )
        compose.setContent { InboxPanes(ONE_PANE, shownOf(cited), NoInboxActions, sources = sources()) }

        compose.onNodeWithText("제출 서류는 성적증명서입니다.").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_excerpt_missed)).assertDoesNotExist()
        compose.onNodeWithText(snapshotLine()).assertIsDisplayed()
        assertEquals(listOf(Excerpts.Ask(SNAPSHOT, EXTRACTION, Locator.DocPath(1, SNAPSHOT, listOf("제출 서류"), 1))), excerptsAsked)
    }

    @Test
    fun `an excerpt that cannot come keeps the fetch line, says why in a line, and 다시 시도 asks again`() {
        answers = listOf(flowOf(Excerpt.Unavailable(Reason.OFFLINE)), flowOf(Excerpt.Shown("신청은 3월 16일까지입니다.", cut = false)))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources()) }

        compose.onNodeWithText(snapshotLine()).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_excerpt_unavailable, text(R.string.inbox_excerpt_reason_offline))).assertIsDisplayed()

        compose.onNodeWithText(text(R.string.materials_retry)).performClick()

        compose.onNodeWithText("신청은 3월 16일까지입니다.").assertIsDisplayed()
        assertEquals(listOf(false, false), largeAsked)
    }

    @Test
    fun `다시 시도 shows the excerpt is being asked again until an answer comes`() {
        // The second ask is a connection attempt still on its way, as MaterialFiles.open is before the Hub answers.
        answers = listOf(flowOf(Excerpt.Unavailable(Reason.OFFLINE)), flow { awaitCancellation() })
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources()) }

        compose.onNodeWithText(text(R.string.materials_retry)).performClick()

        compose.onNodeWithText(text(R.string.inbox_excerpt_coming)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_excerpt_unavailable, text(R.string.inbox_excerpt_reason_offline))).assertDoesNotExist()
    }

    @Test
    fun `an excerpt that waits on pairing offers the way to the link tab`() {
        var toPairing = 0
        answers = listOf(flowOf(Excerpt.Unavailable(Reason.NOT_PAIRED)))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources(onPair = { toPairing++ })) }

        compose.onNodeWithText(text(R.string.materials_to_pairing)).performClick()

        assertEquals(1, toPairing)
    }

    @Test
    fun `an excerpt that waits on room offers the way to the settings tab`() {
        var toSettings = 0
        answers = listOf(flowOf(Excerpt.Unavailable(Reason.NO_ROOM)))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources(onSettings = { toSettings++ })) }

        compose.onNodeWithText(text(R.string.materials_to_settings)).performClick()

        assertEquals(1, toSettings)
        compose.onNodeWithText(text(R.string.materials_retry)).assertDoesNotExist()
    }

    @Test
    fun `a snapshot whose extraction is gone shows no excerpt, not even one read before`() {
        kept = Excerpt.Shown("옛 발췌", cut = false)
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web, extracted = false), NoInboxActions, sources = sources()) }

        compose.onNodeWithText(snapshotLine()).assertIsDisplayed()
        compose.onNodeWithText("옛 발췌").assertDoesNotExist()
        assertEquals(emptyList<Excerpts.Ask>(), excerptsAsked)
    }

    @Test
    fun `a body the Hub no longer holds says so, and offers nothing it cannot do`() {
        answers = listOf(flowOf(Excerpt.Unavailable(Reason.NOT_ON_HUB)))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources()) }

        compose.onNodeWithText(text(R.string.inbox_excerpt_unavailable, text(R.string.inbox_excerpt_reason_not_on_hub))).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.materials_retry)).assertDoesNotExist()
    }

    @Test
    fun `a large excerpt asks first, and is fetched only on yes`() {
        answers = listOf(flowOf(Excerpt.Large(80_000_000)), flowOf(Excerpt.Shown("신청은 3월 16일까지입니다.", cut = false)))
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources()) }

        compose.onNodeWithText(text(R.string.inbox_excerpt_large, Formatter.formatShortFileSize(context, 80_000_000))).assertIsDisplayed()
        assertEquals(listOf(false), largeAsked)

        compose.onNodeWithText(text(R.string.materials_large_fetch)).performClick()

        compose.onNodeWithText("신청은 3월 16일까지입니다.").assertIsDisplayed()
        assertEquals(listOf(false, true), largeAsked)
    }

    @Test
    fun `a doc_path whose block was not found says the head shows in its place`() {
        answers = listOf(flowOf(Excerpt.Shown("머리 문단", cut = false, missed = true)))
        val cited = suggestion("""[{"v":1,"kind":"doc_path","blob":"$SNAPSHOT","heading_path":["없는 제목"],"block_index":4}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(cited), NoInboxActions, sources = sources()) }

        compose.onNodeWithText(text(R.string.inbox_excerpt_missed)).assertIsDisplayed()
        compose.onNodeWithText("머리 문단").assertIsDisplayed()
    }

    @Test
    fun `an excerpt read before shows at once when its card is drawn again, in the place it takes`() {
        kept = Excerpt.Shown("신청은 3월 16일까지입니다.", cut = false)
        answers = listOf(emptyFlow())
        val web = suggestion("""[{"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(web), NoInboxActions, sources = sources()) }

        compose.onNodeWithText("신청은 3월 16일까지입니다.").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.inbox_excerpt_coming)).assertDoesNotExist()
    }

    /** A web page's text is its excerpt, and there is no page to open (#236 decision 13). */
    @Test
    fun `every kind of evidence offers to open but what a web page says`() {
        val cited = suggestion(
            """[{"v":1,"kind":"slide","blob":"$OTHER","slide":3},{"v":1,"kind":"document","blob":"$OTHER"},
                {"v":1,"kind":"media_time","capture":"$ARTIFACT","start_ms":62000,"end_ms":63000},
                {"v":1,"kind":"image_region","blob":"$OTHER","box":[0,0,1,1]},
                {"v":1,"kind":"pdf_page","blob":"$RENDITION","page":7},
                {"v":1,"kind":"web_snapshot","blob":"$SNAPSHOT","url":"https://example.invalid/notice"},
                {"v":1,"kind":"web_snapshot","blob":"$OTHER","url":"https://example.invalid/not-here"},
                {"v":1,"kind":"doc_path","blob":"$SNAPSHOT","heading_path":[],"block_index":0},
                {"v":1,"kind":"hologram","depth":3}]""",
        )
        compose.setContent { InboxPanes(ONE_PANE, shownOf(cited), NoInboxActions, sources = sources()) }

        val offered = compose.onAllNodes(hasClickAction() and hasAnyDescendant(hasText("열기", substring = true) or hasText(text(R.string.inbox_play))), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config[SemanticsProperties.ContentDescription].single() }
        assertEquals(
            listOf(
                text(R.string.inbox_open_slide_named, 3L), text(R.string.inbox_open_file_named), text(R.string.inbox_play_named, "00:01:02"),
                text(R.string.inbox_open_photo_named), text(R.string.inbox_open_page_named, 7),
            ),
            offered,
        )
    }

    @Test
    fun `a page before the first is named as the first, and one past every document by its number`() {
        val cited = suggestion(
            """[{"v":1,"kind":"pdf_page","blob":"$RENDITION","page":-9223372036854775808},
                {"v":1,"kind":"pdf_page","blob":"$RENDITION","page":2147483648}]""",
        )
        compose.setContent { InboxPanes(ONE_PANE, shownOf(cited), NoInboxActions, sources = sources()) }

        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 1)).assertExists()
        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 2147483648L)).assertExists()
    }

    @Test
    fun `a pdf_page opens its Blob at its page in the Inbox, and Back returns to the card where it was`() {
        val cited = suggestion("""[{"v":1,"kind":"pdf_page","blob":"$RENDITION","page":7}]""", "근거 있는 제안")
        // The Inbox shows the greatest rev first: the cited card, cached first, is the last.
        val shown = shownOf(*(listOf(cited) + (1..30).map { suggestion("[]", "제안 $it") }).toTypedArray())
        assertEquals(idOf(cited), shown.cards.last().suggestion.id)
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            InboxPanes(ONE_PANE, shown, NoInboxActions, sources = sources())
        }
        compose.onNodeWithTag(INBOX_LIST).performScrollToKey(cardKey(idOf(cited)))

        compose.onNodeWithContentDescription(text(R.string.inbox_open_page_named, 7)).performClick()

        compose.waitUntil(5_000) { compose.onAllNodesWithText("viewer copy.pdf at 6").fetchSemanticsNodes().isNotEmpty() }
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
                InboxScreen(ONE_PANE, inbox, sources = sources())
            }
        }
        compose.runOnIdle { cited.cite(Locator.PdfPage(1, RENDITION, 1)) }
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

    /** [suggestions] as the Inbox shows them: cached with the web_snapshot Artifact of [SNAPSHOT] and, if [extracted], its extraction, and read by Review. */
    private fun shownOf(vararg suggestions: String, extracted: Boolean = true): Review.Shown {
        store.db.cache().put(CachedRow("artifact", SNAPSHOT_ARTIFACT, ++rev, SNAPSHOT_ROW))
        if (extracted) store.db.cache().put(CachedRow("artifact", EXTRACTION.id, ++rev, EXTRACTION_ROW))
        for (row in suggestions) store.db.cache().put(CachedRow("suggestion", idOf(row), ++rev, row))
        return runBlocking { Review(store.db, ZoneId.of("Asia/Seoul")).observe().first() }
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

        /** The extraction of [SNAPSHOT], whose body the card's excerpt is read from. */
        val EXTRACTION = Excerpts.Extraction("8d9f7780-8536-41ef-855c-f18ad2fa1bf8", "ab".repeat(32))
        val EXTRACTION_ROW = """{"id":"${EXTRACTION.id}","artifact_type":"extraction","subject_ref":"blob:$SNAPSHOT",
            "job_key":"${"34".repeat(32)}","pipeline_version":"1","input_hashes":["$SNAPSHOT"],"content_blob":"${EXTRACTION.body}",
            "created_at":"2026-03-02T01:00:01.000Z"}"""

        /** The web_snapshot Artifact whose content is [SNAPSHOT], as the Hub sends it. */
        const val SNAPSHOT_ROW = """{"id":"$SNAPSHOT_ARTIFACT","artifact_type":"web_snapshot","subject_ref":"capture:0f8fad5b-d9cb-469f-a165-70867728950e",
            "job_key":"$SNAPSHOT","pipeline_version":"1","input_hashes":[],"content_blob":"$SNAPSHOT","created_at":"2026-03-02T01:00:00.000Z",
            "fetched":{"final_url":"https://example.invalid/notice?p=1","media_type":"text/html"}}"""
        val TARGET: Uri = Uri.parse("content://campuslife.test/documents/saved")
        const val LECTURE = "00000000-0000-4000-8000-000000000022"
        const val LECTURE_RENDITION = "00000000-0000-4000-8000-000000000031"

        /** A lecture file, [OTHER], whose rendition is [RENDITION]. */
        val LECTURE_ROW = """{"id":"$LECTURE","capture_id":"00000000-0000-4000-8000-000000000011","blob_sha256":"$OTHER","role":"file",
            "cloud_policy":"local_only","original_filename":"과제.doc","detected_mime":"application/msword"}"""
        val LECTURE_RENDITION_ROW = """{"id":"$LECTURE_RENDITION","artifact_type":"rendition","subject_ref":"blob:$OTHER",
            "job_key":"${"33".repeat(32)}","pipeline_version":"libreoffice-1_24.2","input_hashes":["$OTHER"],"content_blob":"$RENDITION",
            "created_at":"2026-03-02T01:00:00.000Z"}"""
    }
}
