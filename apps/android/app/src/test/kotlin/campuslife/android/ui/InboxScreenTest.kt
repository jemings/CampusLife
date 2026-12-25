package campuslife.android.ui

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.dp
import campuslife.wire.SuggestionState
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.OutboxRow
import campuslife.android.data.Review
import campuslife.android.data.TransferState
import campuslife.android.data.inTransaction
import campuslife.wire.AcceptForm
import campuslife.wire.Capture
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.ItemKind
import campuslife.wire.Inbox
import campuslife.wire.RejectReason
import campuslife.wire.Snapshot
import campuslife.wire.Suggestion
import campuslife.wire.wireJson
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The Inbox tab (#64 PR3): what a card shows of its Suggestion and its decision, and what pressing on it queues. */
@RunWith(AndroidJUnit4::class)
class InboxScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ModelStore
    private val db: CampusLifeDatabase get() = store.db
    private val pressed = Pressed()

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
    }

    @After
    fun close() {
        store.close()
    }

    @Test
    fun `a refused card shows the Hub's reason, and deciding again offers the decisions once more`() {
        val refused = suggestion(create("과제 2"))
        compose.setContent {
            InboxPanes(ONE_PANE, shownOf(listOf(card(refused, Review.Decision.Refused(RejectReason.SCHEMA)))), pressed, begun = InboxModel.Begun(again = pressed.again))
        }

        compose.onNodeWithText(text(R.string.inbox_refused, text(R.string.reason_schema))).assertExists()
        compose.onNodeWithText(text(R.string.inbox_accept)).assertDoesNotExist()

        compose.onNodeWithText(text(R.string.inbox_decide_again)).performClick()
        compose.onNodeWithText(text(R.string.inbox_accept)).performClick()
        assertEquals(listOf("accept ${refused.id}"), pressed.calls)
    }

    @Test
    fun `a suggestion of an action or a Locator kind this build does not know shows as one it cannot show, and is only dismissed`() {
        val action = suggestion("""{"ids":["$ITEM"]}""", action = "merge_items")
        val locator = suggestion(create("메모", "note"), evidence = """[{"v":1,"kind":"hologram_frame","blob":"$SHA","frame":3}]""")
        compose.setContent { InboxPanes(ONE_PANE, shownOf(listOf(card(action), card(locator))), pressed) }

        compose.onNodeWithText(text(R.string.inbox_unknown_kind, "merge_items")).assertExists()
        compose.onNodeWithText(text(R.string.inbox_unknown_kind, "hologram_frame")).assertExists()
        compose.onNodeWithText(text(R.string.inbox_accept)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_edit)).assertDoesNotExist()
        val dismiss = compose.onAllNodesWithText(text(R.string.inbox_dismiss))
        assertEquals(2, dismiss.fetchSemanticsNodes().size)

        dismiss[0].performClick()
        assertEquals(listOf("dismiss ${action.id}"), pressed.calls)
    }

    @Test
    fun `a carry of handwriting says from which file to which, how many pages go and what it does not notice, and is accepted`() {
        val (old, new) = "0a".repeat(32) to "0b".repeat(32)
        val rows = listOf(
            HubRows.attachment(801, 800, old, "file", "week3.pdf"), HubRows.attachment(802, 800, new, "file", "week3 (1).pdf"),
            HubRows.layer(811, old, page = 2, strokes = "a1".repeat(32)), HubRows.layer(812, old, page = 5, strokes = "a2".repeat(32)),
            HubRows.layer(813, new, page = 5, strokes = "a3".repeat(32)),
        )
        rows.forEach(db.cache()::put)
        val id = cached(suggestion("""{"from":"$old","to":"$new"}""", action = "carry_ink"), rev = 900)
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }

        waitFor("필기 이월: 옛 판 week3.pdf → 새 판 week3 (1).pdf")
        compose.onNodeWithText("옛 판의 필기 2쪽을 새 판의 같은 쪽에 복사합니다. 옛 판의 필기는 그대로 남습니다.").assertExists()
        compose.onNodeWithText("그 가운데 1쪽은 새 판에 이미 필기가 있습니다. 그 필기는 바뀌지 않고, 두 필기가 함께 보입니다.").assertExists()
        compose.onNodeWithText(
            "수락하면 새 판의 필기는 전부터 있던 것까지 옛 판의 정책도 따릅니다. 옛 판을 완전히 지워도 그때의 정책이 남고, 나중에 느슨하게 할 수 없습니다.",
        ).assertExists()
        compose.onNodeWithText("쪽 안에서 내용이 밀린 것은 알아차리지 못하므로", substring = true).assertExists()
        compose.onNodeWithText(text(R.string.inbox_edit)).assertDoesNotExist()

        compose.onNodeWithText(text(R.string.inbox_accept)).performClick()
        waitFor(text(R.string.inbox_sending))
        assertEquals(listOf("suggestion.accept" to id), sent().map { it.op to it.entityId })
        assertFalse("edits" in wireJson.parseToJsonElement(sent().single().body).jsonObject)
    }

    @Test
    fun `a card waiting to be sent is locked, and two presses of accept queue one Mutation`() {
        val id = cached(suggestion(create("과제 2")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_accept))

        val press = compose.onNodeWithText(text(R.string.inbox_accept)).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnIdle {
            press()
            press()
        }

        waitFor(text(R.string.inbox_sending))
        assertEquals(listOf("suggestion.accept" to id), sent().map { it.op to it.entityId })
        compose.onNodeWithText(text(R.string.inbox_accept)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_edit)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_dismiss)).assertDoesNotExist()
    }

    @Test
    fun `an accept nobody edited goes out without edits, from the card and from the editor`() {
        cached(suggestion(create("과제 2")), rev = 1)
        cached(suggestion(create("과제 3")), rev = 2)
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("과제 3")

        compose.onAllNodesWithText(text(R.string.inbox_accept))[0].performClick()
        waitFor(text(R.string.inbox_sending))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()

        compose.waitUntil(5_000) { sent().size == 2 }
        for (row in sent()) assertFalse(row.body, "edits" in wireJson.parseToJsonElement(row.body).jsonObject)
    }

    @Test
    fun `the editor shows times in Seoul, and turning all-day on sends the date as a local date`() {
        cached(suggestion(create("과제 2")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()

        compose.onNodeWithText("2026-03-16").assertExists()
        compose.onNodeWithText("23:59").assertExists()
        compose.onNodeWithText(text(R.string.cell_all_day)).performScrollTo().performClick()
        compose.onNodeWithText("23:59").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()

        compose.waitUntil(5_000) { sent().size == 1 }
        assertEquals(
            wireJson.parseToJsonElement("""{"all_day":true,"due_at":{"date":"2026-03-16","tz":"Asia/Seoul"}}"""),
            wireJson.parseToJsonElement(sent().single().body).jsonObject["edits"],
        )
    }

    @Test
    fun `a category outside the examples is kept and shown as it is, and one typed in is checked`() {
        cached(suggestion("""{"kind":"event","title":"해커톤","fields":{"category":"hackathon"}}"""), rev = 1)
        cached(suggestion("""{"kind":"event","title":"학과 초청 강연","fields":{"category":"seminar"}}"""), rev = 2)
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("해커톤")

        compose.onAllNodesWithText(text(R.string.inbox_edit))[1].performClick()
        compose.onNodeWithText("hackathon").performScrollTo().assertIsSelected()
        compose.onNodeWithText(text(R.string.category_seminar)).assertExists()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(5_000) { sent().size == 1 }
        assertFalse(sent().single().body, "edits" in wireJson.parseToJsonElement(sent().single().body).jsonObject)
        waitFor(text(R.string.inbox_sending))

        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(text(R.string.category_seminar)).performScrollTo().assertIsSelected()
        compose.onNodeWithText(text(R.string.category_own)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.category_own_label)).performTextReplacement("Bad Name")
        compose.onNodeWithText(text(R.string.rule_open_name)).assertExists()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().assertIsNotEnabled()

        compose.onNodeWithText(text(R.string.category_own_label)).performTextReplacement("lab_tour")
        compose.onNodeWithText(text(R.string.rule_open_name)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { sent().size == 2 }
        assertEquals(
            JsonObject(mapOf("fields.category" to JsonPrimitive("lab_tour"))),
            wireJson.parseToJsonElement(sent().last().body).jsonObject["edits"],
        )
    }

    @Test
    fun `an accepted card shows the Item it made, and a card whose pair was accepted says so`() {
        val accepted = suggestion(create("과제 2"))
        val pair = suggestion(create("과제 2 (다른 마감)"), conflictsWith = accepted.id)
        val made = card(accepted, Review.Decision.Accepted(Review.MadeItem("과제 2", ItemKind.ASSIGNMENT)))
        compose.setContent { InboxPanes(ONE_PANE, shownOf(listOf(card(pair, pairAccepted = true)), decided = listOf(made)), pressed) }

        compose.onNodeWithText(text(R.string.inbox_accepted_item, "과제 2", text(R.string.kind_assignment))).assertExists()
        compose.onNodeWithText(text(R.string.inbox_pair_accepted)).assertExists()
    }

    /** #117, #64: an accept another device made shows Accepted(null) until the Item comes, and still leads to it. */
    @Test
    fun `an accepted card opens the Item accepting made, one this device has not got too, and an open card offers none`() {
        val opened = mutableListOf<String>()
        val made = suggestion(create("과제 2")).copy(state = SuggestionState.ACCEPTED, createdItemId = MADE)
        val open = suggestion(create("과제 3"))
        compose.setContent {
            InboxPanes(ONE_PANE, shownOf(listOf(card(open)), decided = listOf(card(made, Review.Decision.Accepted(null)))), pressed, onOpenItem = { opened += it })
        }

        compose.onNodeWithText(text(R.string.inbox_accepted)).assertExists()
        compose.onNodeWithText(text(R.string.inbox_open_item)).performScrollTo().performClick()

        assertEquals(listOf(MADE), opened)
    }

    @Test
    fun `a web_snapshot card shows what its snapshot says of the fetch, in Seoul`() {
        val web = suggestion(
            create("공지", "note"),
            evidence = """[{"v":1,"kind":"web_snapshot","blob":"$SHA","url":"https://example.invalid/notice"}]""",
        )
        val snapshot = Snapshot("https://example.invalid/notice?p=1", "text/html", Instant.parse("2026-03-02T01:00:00Z"))
        compose.setContent { InboxPanes(ONE_PANE, shownOf(listOf(card(web, snapshots = mapOf(SHA to snapshot)))), pressed) }

        compose.onNodeWithText("https://example.invalid/notice").assertExists()
        compose.onNodeWithText(text(R.string.inbox_snapshot, "https://example.invalid/notice?p=1", "text/html", "2026-03-02 10:00")).assertExists()
    }

    @Test
    fun `of each part only the first 200 are drawn, and how many more there are shows`() {
        val cards = (1..201).map { card(suggestion(create("제안 %03d".format(it), "note"))) }
        val captures = (1..201).map { capture("수집 %03d".format(it)) }
        compose.setContent { InboxPanes(ONE_PANE, shownOf(cards, captures), pressed) }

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
        compose.onNodeWithText(text(R.string.kind_note)).performClick()
        compose.onNodeWithText(text(R.string.inbox_make)).performClick()

        compose.waitUntil(5_000) { compose.onAllNodesWithText("칠판 사진").fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("item", "relation"), sent().map { it.entity })
        val item = wireJson.parseToJsonElement(sent().first().body).jsonObject.getValue("data").jsonObject
        assertEquals(listOf("선형대수 3주차 판서", ItemKind.NOTE.value), listOf("title", "kind").map { item.getValue(it).jsonPrimitive.content })
    }

    @Test
    fun `the badge counts the cards and captures that wait on the user, not those on their way`() {
        val open = suggestion(create("과제 2"))
        val sending = suggestion(create("과제 3"))
        val refused = suggestion(create("과제 4"))
        val shown = shownOf(
            listOf(card(open), card(sending, Review.Decision.Sending), card(refused, Review.Decision.Refused(null))),
            listOf(capture("칠판 사진")),
        )

        assertEquals(3, InboxModel.awaitingIn(shown))
    }

    @Test
    fun `an edit survives the activity being made again, as folding the phone does`() {
        cached(suggestion("""{"kind":"event","title":"학과 초청 강연","fields":{"category":"seminar"}}"""))
        val model = model()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(text(R.string.category_own)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.category_own_label)).performTextReplacement("lab_tour")

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(5_000) { sent().size == 1 }
        assertEquals(
            JsonObject(mapOf("fields.category" to JsonPrimitive("lab_tour"))),
            wireJson.parseToJsonElement(sent().single().body).jsonObject["edits"],
        )
    }

    @Test
    fun `turning all-day off shows the end that goes out`() {
        cached(
            suggestion(
                """{"kind":"event","title":"축제","all_day":true,"starts_at":{"date":"2026-05-20","tz":"Asia/Seoul"},
                    "ends_at":{"date":"2026-05-20","tz":"Asia/Seoul"},"fields":{}}""",
            ),
        )
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(text(R.string.cell_all_day)).performScrollTo().performClick()

        compose.onAllNodesWithText("2026-05-21").assertCountEquals(1)
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(5_000) { sent().size == 1 }
        val edits = wireJson.parseToJsonElement(sent().single().body).jsonObject.getValue("edits").jsonObject
        assertEquals(Instant.parse("2026-05-20T15:00:00Z"), Instant.parse(edits.getValue("ends_at").jsonPrimitive.content))
    }

    @Test
    fun `turning all-day off in a patch shows the day proposed at the time the Item had`() {
        cached(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"all_day":{"from":false,"to":true},
                    "starts_at":{"from":"2026-03-09T05:00:00.000Z","to":{"date":"2026-03-12","tz":"Asia/Seoul"}}}}""",
                action = "patch_item",
            ),
        )
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText("14:00").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.cell_all_day)).performScrollTo().performClick()

        compose.onNodeWithText("2026-03-12").assertExists()
        compose.onNodeWithText("14:00").assertExists()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(5_000) { sent().size == 1 }
        val edits = wireJson.parseToJsonElement(sent().single().body).jsonObject.getValue("edits").jsonObject
        assertEquals(setOf("all_day", "starts_at"), edits.keys)
        assertEquals(JsonPrimitive(false), edits["all_day"])
        assertEquals(Instant.parse("2026-03-12T05:00:00Z"), Instant.parse(edits.getValue("starts_at").jsonPrimitive.content))
    }

    @Test
    fun `a card decided here stays in sight once the Hub's decision is pulled`() {
        val decided = suggestion(create("과제 2"))
        cached(decided)
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_dismiss))
        compose.onNodeWithText(text(R.string.inbox_dismiss)).performClick()
        waitFor(text(R.string.inbox_sending))

        cached(decided.copy(state = SuggestionState.DISMISSED))

        waitFor(text(R.string.inbox_decided))
        compose.onNodeWithText("과제 2").assertExists()
    }

    @Test
    fun `a card decided on this device shows how it ended after the app starts again`() {
        val decided = suggestion(create("과제 2"))
        cached(decided)
        assertEquals(true, Review(db, SEOUL).dismiss(decided.id))
        db.outbox().move(sent().single().seq, TransferState.SETTLED.column)
        cached(decided.copy(state = SuggestionState.DISMISSED))

        val again = model()
        compose.setContent { InboxScreen(ONE_PANE, again) }

        waitFor(text(R.string.inbox_decided))
        compose.onNodeWithText("과제 2").assertExists()
        compose.onNodeWithText(text(R.string.inbox_dismissed)).assertExists()
    }

    @Test
    fun `a card whose proposal breaks its Item's order says why instead of taking a silent accept`() {
        cachedItem("동아리 박람회")
        cached(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"starts_at":{"from":"2026-03-09T01:00:00.000Z","to":"2026-03-09T05:00:00.000Z"}}}""",
                action = "patch_item",
            ),
        )
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_dismiss))

        compose.onNodeWithText(text(R.string.rule_range_order)).assertExists()
        compose.onNodeWithText(text(R.string.inbox_accept)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.inbox_edit)).assertExists()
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
        waitFor(text(R.string.inbox_dismiss))
        val headline = text(R.string.inbox_patch, "동아리 박람회", text(R.string.cell_title))

        compose.onNodeWithText(headline).assertExists()
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(headline).assertExists()
    }

    @Test
    fun `a patch card whose Item is not cached says it does not know the Item`() {
        cached(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"title":{"from":"동아리 박람회","to":"가을 축제"}}}""",
                action = "patch_item",
            ),
        )
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_dismiss))

        compose.onNodeWithText(text(R.string.inbox_patch, text(R.string.inbox_unknown_item), text(R.string.cell_title))).assertExists()
    }

    @Test
    fun `an edited accept the Outbox no longer takes is told, not dropped`() {
        val gate = Gate()
        val held = store.scope(gate)
        val id = cached(suggestion(create("과제 2")))
        val model = InboxModel(Review(db, SEOUL), held)
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText("과제 2").performTextReplacement("과제 2 (수정)")

        gate.holding {
            assertEquals(true, runBlocking(Dispatchers.IO) { Review(db, SEOUL).dismiss(id) })
            compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        }

        // No accept can be sent any more, and what was typed is there to read.
        waitFor(text(R.string.inbox_gone))
        compose.onNodeWithText("과제 2 (수정)", substring = true).assertExists()
        assertEquals(listOf("suggestion.dismiss" to id), sent().map { it.op to it.entityId })
    }

    @Test
    fun `the date picker opens on the proposed day, so confirming it changes nothing`() {
        cached(suggestion(create("과제 2")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onAllNodesWithText(text(R.string.inbox_pick_date))[1].performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.inbox_ok)).performClick()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(5_000) { sent().size == 1 }
        assertFalse(sent().single().body, "edits" in wireJson.parseToJsonElement(sent().single().body).jsonObject)
    }

    @Test
    fun `confirming the time picker on the proposed time keeps its seconds`() {
        cached(suggestion("""{"kind":"assignment","title":"과제 2","due_at":"2026-03-16T14:59:59.000Z","fields":{"course_id":"$ITEM"}}"""))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(text(R.string.inbox_pick_time)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.inbox_ok)).performClick()
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(5_000) { sent().size == 1 }
        assertFalse(sent().single().body, "edits" in wireJson.parseToJsonElement(sent().single().body).jsonObject)
    }

    @Test
    fun `accepting, dismissing and making an Item from the screen touch the database off the main thread`() {
        ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).build()).use { strict ->
            fun put(entity: String, json: String) = runBlocking(Dispatchers.IO) {
                strict.db.cache().put(CachedRow(entity, wireJson.parseToJsonElement(json).jsonObject.getValue("id").jsonPrimitive.content, ++rev, json))
            }
            fun ops() = runBlocking(Dispatchers.IO) { strict.db.outbox().inState(TransferState.PENDING.column).map { it.op to it.entity } }
            val model = InboxModel(Review(strict.db, SEOUL), strict.scope(Dispatchers.IO))
            compose.setContent { InboxScreen(ONE_PANE, model) }

            put("suggestion", wireJson.encodeToString(Suggestion.serializer(), suggestion(create("과제 2"))))
            waitFor(text(R.string.inbox_accept))
            compose.onNodeWithText(text(R.string.inbox_accept)).performClick()
            waitFor(text(R.string.inbox_sending))

            put("suggestion", wireJson.encodeToString(Suggestion.serializer(), suggestion(create("과제 3"))))
            waitFor("과제 3")
            compose.onNodeWithText(text(R.string.inbox_dismiss)).performClick()
            compose.waitUntil(5_000) { ops().size == 2 }

            put("capture", wireJson.encodeToString(Capture.serializer(), capture("칠판 사진")))
            waitFor("칠판 사진")
            compose.onNodeWithText(text(R.string.inbox_make_title)).performScrollTo().performTextReplacement("판서")
            compose.onNodeWithText(text(R.string.kind_note)).performScrollTo().performClick()
            compose.onNodeWithText(text(R.string.inbox_make)).performScrollTo().performClick()
            compose.waitUntil(5_000) { ops().size == 4 }

            assertEquals(
                listOf("suggestion.accept" to "suggestion", "suggestion.dismiss" to "suggestion", "create" to "item", "create" to "relation"),
                ops(),
            )
        }
    }

    @Test
    fun `system back closes the editor and the list is where it was`() {
        val titles = (1..60).map { "제안 %03d".format(it) }
        for (title in titles) cached(suggestion(create(title, "note")))
        val model = model()
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            InboxScreen(ONE_PANE, model)
        }
        waitFor("제안 060")
        compose.onNodeWithTag(INBOX_LIST).performScrollToKey(cardKey(cardIdTitled("제안 030")))
        compose.onAllNodesWithText(text(R.string.inbox_edit))[0].performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(text(R.string.cell_title)).assertExists()

        compose.runOnIdle { back!!.onBackPressed() }

        compose.onNodeWithText(text(R.string.cell_title)).assertDoesNotExist()
        compose.onNodeWithText("제안 030").assertIsDisplayed()
    }

    @Test
    fun `a card's decisions are held back from the press until the Inbox shows the decision`() {
        val gate = Gate()
        val held = store.scope(gate)
        val id = cached(suggestion(create("과제 2")))
        val model = InboxModel(Review(db, SEOUL), held)
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_accept))

        gate.holding {
            compose.onNodeWithText(text(R.string.inbox_accept)).performClick()

            compose.onNodeWithText(text(R.string.inbox_accept)).assertIsNotEnabled()
            compose.onNodeWithText(text(R.string.inbox_dismiss)).assertIsNotEnabled()
        }
        waitFor(text(R.string.inbox_sending))
        assertEquals(listOf("suggestion.accept" to id), sent().map { it.op to it.entityId })
    }

    @Test
    @Config(qualifiers = "w411dp-h3000dp")
    fun `the touch areas of a card's, a capture's and the editor's buttons and chips keep apart`() {
        cached(suggestion("""{"kind":"event","title":"학과 초청 강연","starts_at":"2026-03-09T01:00:00.000Z","fields":{"category":"seminar"}}"""))
        cached(wireJson.encodeToString(Capture.serializer(), capture("칠판 사진")), entity = "capture")
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("칠판 사진")
        compose.assertTouchAreasApart()

        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(text(R.string.category_own)).performScrollTo().performClick()
        compose.assertTouchAreasApart()
    }

    private fun cardIdTitled(title: String): String = madeTitled.getValue(title)

    private fun cachedItem(title: String) = cached(
        """{"id":"$ITEM","kind":"event","schema_version":1,"title":"$title",
            "starts_at":"2026-03-09T01:00:00.000Z","ends_at":"2026-03-09T03:00:00.000Z","fields":{},"rev":1}""",
        entity = "item",
    )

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

    @Test
    fun `a slug typed in that begins with an example keeps its field until it is typed out`() {
        cached(suggestion("""{"kind":"event","title":"학과 초청 강연","fields":{"category":"seminar"}}"""))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(text(R.string.category_own)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.category_own_label)).performTextReplacement("festival")
        compose.onNodeWithText(text(R.string.category_own_label)).performTextReplacement("festival_night")
        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(5_000) { sent().size == 1 }
        assertEquals(
            JsonObject(mapOf("fields.category" to JsonPrimitive("festival_night"))),
            wireJson.parseToJsonElement(sent().single().body).jsonObject["edits"],
        )
    }

    @Test
    fun `a press the Hub refuses before the Inbox shows it on its way leaves the card to be decided again`() {
        val id = cached(suggestion(create("과제 2")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_accept))

        // the Flow's next read already sees the refusal, as when a pass answers while a long read of the Inbox runs
        compose.runOnIdle {
            db.inTransaction {
                model.accept(id)
                db.outbox().move(db.outbox().lastOf("suggestion", id)!!.seq, TransferState.REJECTED.column)
            }
        }

        waitFor(text(R.string.inbox_decide_again))
        compose.onNodeWithText(text(R.string.inbox_decide_again)).performClick()
        compose.onNodeWithText(text(R.string.inbox_accept)).assertIsEnabled()
        compose.onNodeWithText(text(R.string.inbox_dismiss)).assertIsEnabled()
    }

    @Test
    fun `a card refused after it showed on its way takes a decision again`() {
        cached(suggestion(create("과제 2")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_accept))
        compose.onNodeWithText(text(R.string.inbox_accept)).performClick()
        waitFor(text(R.string.inbox_sending))

        db.outbox().move(sent().single().seq, TransferState.REJECTED.column)

        waitFor(text(R.string.inbox_decide_again))
        compose.onNodeWithText(text(R.string.inbox_decide_again)).performClick()
        compose.onNodeWithText(text(R.string.inbox_dismiss)).assertIsEnabled()
    }

    @Test
    fun `a press the Outbox does not take leaves the card's other decisions open`() {
        val gate = Gate()
        val held = store.scope(gate)
        cachedItem("동아리 박람회")
        cached(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"starts_at":{"from":"2026-03-09T01:00:00.000Z","to":"2026-03-09T02:00:00.000Z"}}}""",
                action = "patch_item",
            ),
        )
        val model = InboxModel(Review(db, SEOUL), held)
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_accept))

        gate.holding {
            // the Item is pulled with an end the proposed start now passes; the screen still shows the card it had
            cached(
                """{"id":"$ITEM","kind":"event","schema_version":1,"title":"동아리 박람회",
                    "starts_at":"2026-03-09T01:00:00.000Z","ends_at":"2026-03-09T01:30:00.000Z","fields":{},"rev":2}""",
                entity = "item",
            )
            compose.onNodeWithText(text(R.string.inbox_accept)).performClick()
        }

        waitFor(text(R.string.rule_range_order))
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(text(R.string.inbox_dismiss)) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(sent().isEmpty())
    }

    @Test
    fun `the notice of an edited accept not sent shows within the screen`() {
        cached(suggestion(create("과제 2")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText("과제 2").performTextReplacement("과제 2 (수정)")
        store.fillDisk()

        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()

        waitFor(text(R.string.inbox_edit_not_sent))
        val top = compose.onNodeWithText(text(R.string.inbox_edit_not_sent)).fetchSemanticsNode().positionInRoot.y
        assertTrue("the notice starts at y=$top px, above the list's top", top >= 0f)
        compose.onNodeWithText(text(R.string.inbox_edit_not_sent)).assertIsDisplayed()
        compose.onNodeWithText("과제 2 (수정)").assertExists()
    }

    @Test
    fun `an edited accept the form refuses as its Item changed is told on the editor`() {
        val gate = Gate()
        val held = store.scope(gate)
        cachedItem("동아리 박람회")
        cached(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"starts_at":{"from":"2026-03-09T01:00:00.000Z","to":"2026-03-09T02:00:00.000Z"}}}""",
                action = "patch_item",
            ),
        )
        val model = InboxModel(Review(db, SEOUL), held)
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()

        gate.holding {
            cached(
                """{"id":"$ITEM","kind":"event","schema_version":1,"title":"동아리 박람회",
                    "starts_at":"2026-03-09T01:00:00.000Z","ends_at":"2026-03-09T01:30:00.000Z","fields":{},"rev":2}""",
                entity = "item",
            )
            compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        }

        waitFor(text(R.string.inbox_edit_not_sent))
        assertTrue(sent().isEmpty())
    }

    /** "다시 결정" starts from the proposal: what was typed for the refused accept is not in it. */
    @Test
    fun `an accept the Hub refused says so of what was changed, and one as proposed does not`() {
        val edited = cached(suggestion(create("과제 2")))
        cached(suggestion(create("과제 3")))
        val review = Review(db, SEOUL)
        assertTrue(review.accept(edited, mapOf(Cell.TITLE to CellValue.Text("고친 제목"))))
        db.outbox().move(sent().single().seq, TransferState.REJECTED.column)
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_decide_again))
        compose.onNodeWithText(text(R.string.inbox_refused_edits)).assertExists()

        model.dismiss(edited)
        compose.waitUntil(5_000) { sent().size == 1 }
        db.outbox().move(sent().single().seq, TransferState.REJECTED.column)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(text(R.string.inbox_refused_edits)).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithText(text(R.string.inbox_decide_again)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `the cards that wait on the user show first, above what this device decided before`() {
        val review = Review(db, SEOUL)
        val before = (1..8).map { suggestion(create("지난 과제 $it")) }
        for (each in before) {
            cached(each)
            assertTrue(review.dismiss(each.id))
        }
        for (row in sent()) db.outbox().move(row.seq, TransferState.SETTLED.column)
        for (each in before) cached(each.copy(state = SuggestionState.DISMISSED))
        cached(suggestion(create("새 과제")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_decided))

        compose.onNodeWithText("새 과제").assertIsDisplayed()
    }

    @Test
    fun `a card on its way shows once, among the open ones`() {
        cached(suggestion(create("과제 2")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_dismiss))
        compose.onNodeWithText(text(R.string.inbox_dismiss)).performClick()
        waitFor(text(R.string.inbox_sending))

        compose.onNodeWithText(text(R.string.inbox_decided)).assertDoesNotExist()
        compose.onAllNodesWithText("과제 2").assertCountEquals(1)
    }

    @Test
    fun `the cards this device decided show the last decided first`() {
        val first = suggestion(create("과제 1"))
        val second = suggestion(create("과제 2"))
        cached(first)
        cached(second)
        val review = Review(db, SEOUL)
        assertTrue(review.dismiss(first.id))
        assertTrue(review.dismiss(second.id))
        for (row in sent()) db.outbox().move(row.seq, TransferState.SETTLED.column)
        cached(second.copy(state = SuggestionState.DISMISSED))
        cached(first.copy(state = SuggestionState.DISMISSED))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_decided))

        val y = { title: String -> compose.onNodeWithText(title).fetchSemanticsNode().positionInRoot.y }
        assertTrue(y("과제 2") < y("과제 1"))
    }

    @Test
    fun `of the cards this device decided at most Inbox ROWS are kept, the last decided first`() {
        val review = Review(db, SEOUL)
        val all = (1..201).map { suggestion(create("과제 %03d".format(it), "note")) }
        for (each in all) {
            cached(each)
            assertTrue(review.dismiss(each.id))
        }
        for (row in sent()) db.outbox().move(row.seq, TransferState.SETTLED.column)
        for (each in all) cached(each.copy(state = SuggestionState.DISMISSED))

        val shown = runBlocking { review.observe().first() }

        assertEquals(Inbox.ROWS, shown.decided.size)
        assertEquals("과제 201", shown.decided.first().suggestion.proposed.getValue("title").jsonPrimitive.content)
    }

    @Test
    fun `a card whose decision here was refused, and which was decided elsewhere, is not one this device decided`() {
        val refused = suggestion(create("과제 2"))
        cached(refused)
        assertTrue(Review(db, SEOUL).dismiss(refused.id))
        db.outbox().move(sent().single().seq, TransferState.REJECTED.column)
        cached(refused.copy(state = SuggestionState.DISMISSED))
        cached(suggestion(create("과제 3")))
        val model = model()
        compose.setContent { InboxScreen(ONE_PANE, model) }
        waitFor("과제 3")

        compose.onNodeWithText(text(R.string.inbox_decided)).assertDoesNotExist()
        compose.onNodeWithText("과제 2").assertDoesNotExist()
    }

    @Test
    fun `a time and all-day the user set survive the activity being made again`() {
        cached(suggestion("""{"kind":"assignment","title":"과제 2","due_at":"2026-03-16T14:59:59.000Z","fields":{"course_id":"$ITEM"}}"""))
        val model = model()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { InboxScreen(ONE_PANE, model) }
        waitFor(text(R.string.inbox_edit))
        compose.onNodeWithText(text(R.string.inbox_edit)).performClick()
        compose.onNodeWithText(text(R.string.inbox_pick_time)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.inbox_ok)).performClick()
        compose.onNodeWithText(text(R.string.cell_all_day)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.cell_all_day)).performScrollTo().performClick()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText(text(R.string.inbox_accept)).performScrollTo().performClick()
        compose.waitUntil(5_000) { sent().size == 1 }
        assertFalse(sent().single().body, "edits" in wireJson.parseToJsonElement(sent().single().body).jsonObject)
    }

    @Test
    fun `system back with the editor closed is left to the activity`() {
        cached(suggestion(create("과제 2")))
        val model = model()
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            InboxScreen(ONE_PANE, model)
        }
        waitFor(text(R.string.inbox_edit))
        compose.runOnIdle { assertFalse(back!!.hasEnabledCallbacks()) }
    }

    private fun model(): InboxModel = InboxModel(Review(db, SEOUL), store.scope())

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun waitFor(text: String) =
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun sent(): List<OutboxRow> = db.outbox().inState(TransferState.PENDING.column)

    private var rev = 0L

    private fun cached(suggestion: Suggestion, rev: Long = ++this.rev): String {
        cached(wireJson.encodeToString(Suggestion.serializer(), suggestion), rev = rev)
        return suggestion.id
    }

    private fun cached(json: String, entity: String = "suggestion", rev: Long = ++this.rev) {
        val id = wireJson.parseToJsonElement(json).jsonObject.getValue("id").jsonPrimitive.content
        db.cache().put(CachedRow(entity, id, rev, json))
    }

    private fun shownOf(cards: List<Review.Card>, captures: List<Capture> = emptyList(), decided: List<Review.Card> = emptyList()) =
        Review.Shown(cards, captures, decided) { id -> (cards + decided).firstOrNull { it.suggestion.id == id } }

    private fun card(
        suggestion: Suggestion,
        decision: Review.Decision = Review.Decision.Open,
        pairAccepted: Boolean = false,
        snapshots: Map<String, Snapshot> = emptyMap(),
    ) = Review.Card(suggestion, decision, pairAccepted, AcceptForm.of(suggestion, SEOUL), snapshots)

    private var made = 0

    private val madeTitled = HashMap<String, String>()

    private fun suggestion(proposed: String, action: String = "create_item", evidence: String = "[]", conflictsWith: String? = null): Suggestion {
        val pair = conflictsWith?.let { ""","conflicts_with":["$it"]""" }.orEmpty()
        val suggestion = wireJson.decodeFromString(
            Suggestion.serializer(),
            """{"id":"${uuid(++made)}","source_artifact_id":"$ARTIFACT","action":"$action","proposed":$proposed,"evidence":$evidence,
                "fingerprint":"$SHA","state":"open"$pair}""",
        )
        suggestion.proposed["title"]?.let { madeTitled[it.jsonPrimitive.content] = suggestion.id }
        return suggestion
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

    /** What the screen asked of its model, in order. */
    private class Pressed : InboxActions by NoInboxActions {
        val calls = mutableListOf<String>()
        var again by mutableStateOf(emptySet<String>())

        override fun accept(suggestionId: String) {
            calls += "accept $suggestionId"
        }

        override fun dismiss(suggestionId: String) {
            calls += "dismiss $suggestionId"
        }

        override fun decideAgain(suggestionId: String) {
            again = again + suggestionId
        }
    }

    private companion object {
        val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
        const val ARTIFACT = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
        const val ITEM = "16fd2706-8baf-433b-82eb-8c7fada847da"
        const val MADE = "26fd2706-8baf-433b-82eb-8c7fada847db"
        const val DEVICE = "5d1e7a2c-0b3f-4c6d-8e9a-1b2c3d4e5f60"
        const val SHA = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
    }
}
