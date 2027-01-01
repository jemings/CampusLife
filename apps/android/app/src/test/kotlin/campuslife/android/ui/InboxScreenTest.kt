package campuslife.android.ui

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.capture.Shares
import campuslife.android.cards.StudyCourse
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Phone
import campuslife.android.data.Review
import campuslife.android.data.applied
import campuslife.android.data.memoryDatabase
import campuslife.wire.Capture
import campuslife.wire.CreateItem
import campuslife.wire.CreateRelation
import campuslife.wire.Inbox
import campuslife.wire.ItemKind
import campuslife.wire.Mutation
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RelationType
import campuslife.wire.Snapshot
import campuslife.wire.Suggestion
import campuslife.wire.wireJson
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The Inbox tab (#64): what a card shows of its Suggestion, which takes no decision here, and the Item made of a Capture. */
@RunWith(AndroidJUnit4::class)
class InboxScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ModelStore(memoryDatabase())
    private val db: CampusLifeDatabase get() = store.db

    @After
    fun close() = store.close()

    /** The owner has no part that takes a Suggestion until #315: a button would throw UnsupportedOp. */
    @Test
    fun `a suggestion shows what it proposes and offers nothing to press, and why is said`() {
        val pair = suggestion(create("시험 3월 27일", "note"))
        val cards = listOf(
            card(suggestion(create("과제 2"))),
            card(suggestion("""{"ids":["$ITEM"]}""", action = "merge_items")),
            card(suggestion(create("시험 3월 20일", "note"), conflictsWith = pair.id)),
            card(pair, pairAccepted = true),
        )
        compose.setContent { InboxPanes(ONE_PANE, shownOf(cards), NoInboxActions) }

        compose.onNodeWithText("과제 2").assertExists()
        compose.onNodeWithText(text(R.string.inbox_unknown_kind, "merge_items")).assertExists()
        compose.onNodeWithText(text(R.string.inbox_conflicts)).assertExists()
        compose.onNodeWithText(text(R.string.inbox_pair_accepted)).assertExists()
        compose.onNodeWithText(text(R.string.inbox_suggestions_later)).assertExists()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
    }

    @Test
    fun `a carry of handwriting says from which file to which, how many pages go and how many have some there`() {
        val (old, new) = "0a".repeat(32) to "0b".repeat(32)
        val rows = listOf(
            HubRows.attachment(801, 800, old, "file", "week3.pdf"), HubRows.attachment(802, 800, new, "file", "week3 (1).pdf"),
            HubRows.layer(811, old, page = 2, strokes = "a1".repeat(32)), HubRows.layer(812, old, page = 5, strokes = "a2".repeat(32)),
            HubRows.layer(813, new, page = 5, strokes = "a3".repeat(32)),
        )
        rows.forEach(db.cache()::put)
        cached(suggestion("""{"from":"$old","to":"$new"}""", action = "carry_ink"))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }

        waitFor("필기 이월: 옛 판 week3.pdf → 새 판 week3 (1).pdf")
        compose.onNodeWithText("옛 판의 필기 2쪽을 새 판의 같은 쪽에 복사합니다. 옛 판의 필기는 그대로 남습니다.").assertExists()
        compose.onNodeWithText("그 가운데 1쪽은 새 판에 이미 필기가 있습니다. 그 필기는 바뀌지 않고, 두 필기가 함께 보입니다.").assertExists()
    }

    @Test
    fun `a web_snapshot card shows what its snapshot says of the fetch, in Seoul`() {
        val web = suggestion(
            create("공지", "note"),
            evidence = """[{"v":1,"kind":"web_snapshot","blob":"$SHA","url":"https://example.invalid/notice"}]""",
        )
        val snapshot = Snapshot("https://example.invalid/notice?p=1", "text/html", Instant.parse("2026-03-02T01:00:00Z"))
        compose.setContent { InboxPanes(ONE_PANE, shownOf(listOf(card(web, snapshots = mapOf(SHA to snapshot)))), NoInboxActions) }

        compose.onNodeWithText("https://example.invalid/notice").assertExists()
        compose.onNodeWithText(text(R.string.inbox_snapshot, "https://example.invalid/notice?p=1", "text/html", "2026-03-02 10:00")).assertExists()
    }

    @Test
    fun `of each part only the first 200 are drawn, and how many more there are shows`() {
        val cards = (1..201).map { card(suggestion(create("제안 %03d".format(it), "note"))) }
        val captures = (1..201).map { capture("수집 %03d".format(it)) }
        compose.setContent { InboxPanes(ONE_PANE, shownOf(cards, captures), NoInboxActions) }

        compose.onNodeWithTag(INBOX_LIST).performScrollToKey(cardKey(cards[199].suggestion.id))
        compose.onNodeWithText("제안 200").assertExists()
        compose.onNodeWithText("제안 201").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_more, 1)).assertExists()

        compose.onNodeWithTag(INBOX_LIST).performScrollToKey(captureKey(captures[199].id))
        compose.onNodeWithText("수집 200").assertExists()
        compose.onNodeWithText("수집 201").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_more, 1)).assertExists()
    }

    @Test
    fun `making an Item of an unclassified capture takes it out of the Inbox`() {
        cached(wireJson.encodeToString(Capture.serializer(), capture("칠판 사진")), entity = "capture")
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("칠판 사진")

        compose.onNodeWithText(text(R.string.inbox_make)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.inbox_make_title)).performTextReplacement("선형대수 3주차 판서")
        compose.onNodeWithText(text(R.string.kind_task)).performClick()
        compose.onNodeWithText(text(R.string.inbox_make)).performClick()

        compose.waitUntil(5_000) { compose.onAllNodesWithText("칠판 사진").fetchSemanticsNodes().isEmpty() }
        val (item, relation) = db.applied()
        assertEquals("선형대수 3주차 판서" to ItemKind.TASK, (item as CreateItem).data.let { it.title to it.kind })
        assertEquals(RelationType.EVIDENCE, (relation as CreateRelation).data.type)
    }

    /** A Suggestion waits on #315 and not on the user. */
    @Test
    fun `the badge counts the captures that wait on the user alone`() {
        cached(suggestion(create("과제 2")))
        cached(wireJson.encodeToString(Capture.serializer(), capture("칠판 사진")), entity = "capture")

        assertEquals(1, runBlocking { withTimeout(5_000) { model().awaiting.first { it > 0 } } })
    }

    @Test
    fun `an assignment is made of a capture once its course is chosen, and no other kind asks for one`() {
        for (row in listOf(HubRows.capture(2, "보고서 안내"), HubRows.course(8, "자료구조"), HubRows.course(9, "선형대수"))) db.cache().put(row)
        val model = model()
        val courses = listOf(StudyCourse(HubRows.id(8), "자료구조"), StudyCourse(HubRows.id(9), "선형대수"))
        compose.setContent { InboxScreen(ONE_PANE, model, courses = courses) }
        waitFor("보고서 안내")
        model.type(HubRows.id(2)) { it.copy(title = "보고서") }
        compose.onNodeWithText(text(R.string.kind_task)).performScrollTo().performClick()
        compose.onNodeWithText("선형대수").assertDoesNotExist()

        compose.onNodeWithText(text(R.string.kind_assignment)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.inbox_make)).assertIsNotEnabled()
        compose.onNodeWithText("선형대수").performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.inbox_make)).performScrollTo().performClick()

        compose.waitUntil(5_000) { db.applied().size == 2 }
        val made = db.applied().filterIsInstance<CreateItem>().single().data
        assertEquals(listOf("보고서", """{"course_id":"${HubRows.id(9)}"}"""), listOf(made.title, "${made.fields}"))
    }

    /** In the trash or gone for good; it is there again as it was chosen once it is restored. */
    @Test
    fun `a course that went since it was chosen is not chosen any more, and the card says what is missing`() {
        for (row in listOf(HubRows.capture(2, "보고서 안내"), HubRows.course(8, "자료구조"), HubRows.course(9, "선형대수", deleted = true))) db.cache().put(row)
        val model = model()
        var courses by mutableStateOf(listOf(StudyCourse(HubRows.id(8), "자료구조"), StudyCourse(HubRows.id(9), "선형대수")))
        compose.setContent { InboxScreen(ONE_PANE, model, courses = courses) }
        waitFor("보고서 안내")
        model.type(HubRows.id(2)) { it.copy(title = "보고서", kind = "assignment", course = HubRows.id(9)) }

        for (gone in listOf(HubRows.id(7), HubRows.id(9))) {
            model.type(HubRows.id(2)) { it.copy(course = gone) }
            model.makeItem(HubRows.id(2))
            compose.waitUntil(5_000) { model.pressed.value.isEmpty() }
            assertEquals("pressed before the screen showed it", emptyList<Any>(), db.applied())
        }
        compose.onNodeWithText(text(R.string.create_refused_no_course)).assertDoesNotExist()
        courses = courses.take(1)

        waitFor(text(R.string.create_refused_no_course))
        compose.onNodeWithText(text(R.string.inbox_make)).assertIsNotEnabled()
        compose.onNodeWithText("자료구조").performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.create_refused_no_course)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_make)).performScrollTo().performClick()
        compose.waitUntil(5_000) { db.applied().size == 2 }
    }

    @Test
    fun `a patch card names the Item it changes`() {
        cachedItem("동아리 박람회")
        cached(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"title":{"from":"동아리 박람회","to":"가을 축제"}}}""",
                action = "patch_item",
            ),
        )
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }

        waitFor(text(R.string.inbox_patch, "동아리 박람회", text(R.string.cell_title)))
    }

    @Test
    fun `a patch card whose Item is not here says it does not know the Item`() {
        cached(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"title":{"from":"동아리 박람회","to":"가을 축제"}}}""",
                action = "patch_item",
            ),
        )
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }

        waitFor(text(R.string.inbox_patch, text(R.string.inbox_unknown_item), text(R.string.cell_title)))
    }

    @Test
    fun `making an Item from the screen touches the database off the main thread`() {
        ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).build()).use { strict ->
            val model = InboxModel(Review(strict.db), strict.scope(Dispatchers.IO))
            compose.setContent { InboxScreen(ONE_PANE, model) }
            val row = capture("칠판 사진")
            runBlocking(Dispatchers.IO) { strict.db.cache().put(CachedRow("capture", row.id, 1, wireJson.encodeToString(Capture.serializer(), row))) }
            waitFor("칠판 사진")

            type("판서")
            compose.onNodeWithText(text(R.string.inbox_make)).performClick()

            compose.waitUntil(5_000) { runBlocking(Dispatchers.IO) { strict.db.applied() }.size == 2 }
        }
    }

    @Test
    fun `a capture pressed takes no other press until the Inbox shows it no more`() {
        val gate = Gate()
        cached(wireJson.encodeToString(Capture.serializer(), capture("칠판 사진")), entity = "capture")
        val model = InboxModel(Review(db), store.scope(gate))
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("칠판 사진")
        type("판서")

        gate.holding {
            compose.onNodeWithText(text(R.string.inbox_make)).performClick()

            compose.onNodeWithText(text(R.string.inbox_make)).assertIsNotEnabled()
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("칠판 사진").fetchSemanticsNodes().isEmpty() }
        assertEquals(2, db.applied().size)
    }

    @Test
    fun `an Item the store does not take leaves what was typed, and is told of and pressed again`() {
        cached(wireJson.encodeToString(Capture.serializer(), capture("칠판 사진")), entity = "capture")
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("칠판 사진")
        type("판서")
        store.fillDisk()

        compose.onNodeWithText(text(R.string.inbox_make)).performClick()

        waitFor(text(R.string.inbox_make_lost, "판서"))
        assertEquals(emptyList<Mutation>(), db.applied())
        store.freeDisk()
        compose.onNodeWithText(text(R.string.inbox_make)).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("칠판 사진").fetchSemanticsNodes().isEmpty() }
    }

    @Test
    @Config(qualifiers = "w411dp-h3000dp")
    fun `the touch areas of a capture's buttons and chips keep apart`() {
        cached(wireJson.encodeToString(Capture.serializer(), capture("칠판 사진")), entity = "capture")
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("칠판 사진")

        compose.assertTouchAreasApart()
    }

    @Test
    fun `system back is left to the activity`() {
        cached(suggestion(create("과제 2")))
        val model = model()
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            InboxScreen(ONE_PANE, model)
        }
        waitFor("과제 2")
        compose.runOnIdle { assertFalse(back!!.hasEnabledCallbacks()) }
    }

    /** Another app's text is an original, and nothing else of the Capture says what it is (D2). */
    @Test
    fun `a text another app shared is read on its card, a long one whole when it is asked for`() {
        val lines = (1..4_000).map { "%04d번째 줄입니다.".format(it) }
        sharing("동아리 모집 마감 3월 9일", lines.joinToString("\n")) { _, model ->
            compose.setContent { InboxScreen(ONE_PANE, model) }
            waitFor(text(R.string.words_whole))
            compose.onNode(hasText(lines[0], substring = true)).assertExists()
            compose.onNode(hasText(lines[200], substring = true)).assertDoesNotExist()

            compose.onNodeWithText(text(R.string.words_whole)).performScrollTo().performClick()

            compose.onNodeWithTag(WHOLE_TEXT).performScrollToNode(hasText(lines.last(), substring = true))
            compose.onNode(hasText(lines.last(), substring = true)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.capture_close)).performClick()
            compose.onNodeWithTag(WHOLE_TEXT).assertDoesNotExist()

            compose.onNodeWithTag(INBOX_LIST).performScrollToIndex(2)
            waitFor("동아리 모집 마감 3월 9일")
        }
    }

    @Test
    fun `a shared text whose original cannot be read says so, and no Item is made without it`() {
        sharing("동아리 모집 마감 3월 9일") { phone, model ->
            compose.setContent { InboxScreen(ONE_PANE, model) }
            waitFor("동아리 모집 마감 3월 9일")
            assertTrue(phone.files.file(phone.files.all().single()).delete())
            type("동아리")
            compose.onNodeWithText(text(R.string.inbox_make)).performClick()

            waitFor(text(R.string.inbox_make_unread, "동아리"))
            assertEquals(emptyList<String>(), phone.items.items().map { it.title })
        }
    }

    @Test
    fun `a shared text that is gone says so on its card`() {
        sharing("동아리 모집 마감 3월 9일") { phone, model ->
            assertTrue(phone.files.file(phone.files.all().single()).delete())
            compose.setContent { InboxScreen(ONE_PANE, model) }

            waitFor(text(R.string.words_unreadable))
        }
    }

    @Test
    fun `a title longer than a row may hold is said so, stays as typed and makes nothing`() {
        val row = capture("칠판 사진")
        cached(wireJson.encodeToString(Capture.serializer(), row), entity = "capture")
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("칠판 사진")
        type("판서")
        compose.onNodeWithText(text(R.string.inbox_make)).assertIsEnabled()

        compose.runOnIdle { model.type(row.id) { it.copy(title = "가".repeat(100_001)) } }

        compose.onNodeWithText(text(R.string.words_too_long)).assertExists()
        compose.onNodeWithText(text(R.string.inbox_make)).assertIsNotEnabled()
    }

    /** The Inbox over a phone another app shared [texts] with, whose originals are files. */
    private fun sharing(vararg texts: String, test: (Phone, InboxModel) -> Unit) {
        Phone(folder.root).use { phone ->
            for (text in texts) Shares(phone.captures).keep(Origin(OriginType.SHARE), text, emptyList())
            ModelStore(phone.db).use { live -> test(phone, InboxModel(Review(phone.owner, phone.files), live.scope(Dispatchers.IO))) }
        }
    }

    /** A dispatcher that runs on IO, or while [holding] keeps what it is given until the block ends. */
    private class Gate : CoroutineDispatcher() {
        @Volatile
        private var held = false
        private val kept = ConcurrentLinkedQueue<Runnable>()

        fun holding(block: () -> Unit) {
            held = true
            try {
                block()
            } finally {
                held = false
                while (true) Dispatchers.IO.dispatch(Dispatchers.IO, kept.poll() ?: break)
            }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (held) kept += block else Dispatchers.IO.dispatch(context, block)
        }
    }

    private fun type(title: String) {
        compose.onNodeWithText(text(R.string.inbox_make_title)).performScrollTo().performTextReplacement(title)
        compose.onNodeWithText(text(R.string.kind_task)).performScrollTo().performClick()
    }

    private fun cachedItem(title: String) = cached(
        """{"id":"$ITEM","kind":"event","schema_version":1,"title":"$title",
            "starts_at":"2026-03-09T01:00:00.000Z","ends_at":"2026-03-09T03:00:00.000Z","fields":{},"rev":1}""",
        entity = "item",
    )

    private fun model(): InboxModel = InboxModel(Review(db), store.scope())

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun waitFor(text: String) =
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private var rev = 0L

    private fun cached(suggestion: Suggestion) = cached(wireJson.encodeToString(Suggestion.serializer(), suggestion))

    private fun cached(json: String, entity: String = "suggestion") {
        val id = wireJson.parseToJsonElement(json).jsonObject.getValue("id").jsonPrimitive.content
        db.cache().put(CachedRow(entity, id, ++rev, json))
    }

    private fun shownOf(cards: List<Review.Card>, captures: List<Capture> = emptyList()) = Review.Shown(cards, captures)

    private fun card(suggestion: Suggestion, pairAccepted: Boolean = false, snapshots: Map<String, Snapshot> = emptyMap()) =
        Review.Card(suggestion, pairAccepted, snapshots)

    private var made = 0

    private fun suggestion(proposed: String, action: String = "create_item", evidence: String = "[]", conflictsWith: String? = null): Suggestion {
        val pair = conflictsWith?.let { ""","conflicts_with":["$it"]""" }.orEmpty()
        return wireJson.decodeFromString(
            Suggestion.serializer(),
            """{"id":"${uuid(++made)}","source_artifact_id":"$ARTIFACT","action":"$action","proposed":$proposed,"evidence":$evidence,
                "fingerprint":"$SHA","state":"open"$pair}""",
        )
    }

    private fun capture(note: String): Capture = wireJson.decodeFromString(
        Capture.serializer(),
        """{"id":"${uuid(++made)}","device_id":"$DEVICE","created_at":"2026-03-02T00:00:00.000Z","origin":{"type":"manual"},"user_note":"$note"}""",
    )

    private fun create(title: String, kind: String = "assignment"): String = when (kind) {
        "assignment" -> """{"kind":"assignment","title":"$title","due_at":"2026-03-16T14:59:00.000Z","fields":{"course_id":"$ITEM"}}"""
        else -> """{"kind":"$kind","title":"$title","fields":{}}"""
    }

    private fun uuid(n: Int) = "%08x-0000-4000-8000-%012x".format(n, n)

    private companion object {
        const val ARTIFACT = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
        const val ITEM = "16fd2706-8baf-433b-82eb-8c7fada847da"
        const val DEVICE = "5d1e7a2c-0b3f-4c6d-8e9a-1b2c3d4e5f60"
        const val SHA = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
    }
}
