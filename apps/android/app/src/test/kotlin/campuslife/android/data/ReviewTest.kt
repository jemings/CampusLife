package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.data.SyncStoreTest.MovingClock
import campuslife.android.sync.FakeHub
import campuslife.android.sync.HubClient
import campuslife.android.sync.SyncEngine
import campuslife.android.sync.SyncOutcome
import campuslife.wire.AcceptSuggestion
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.CreateItem
import campuslife.wire.CreateRelation
import campuslife.wire.EditRule
import campuslife.wire.Edits
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.RejectReason
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.Snapshot
import campuslife.wire.wireJson
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReviewTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = MovingClock(Instant.parse("2026-03-02T01:00:00.123Z"))
    private val hub = FakeHub()
    private lateinit var db: CampusLifeDatabase
    private lateinit var store: SyncStore
    private lateinit var review: Review

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        store = SyncStore(db, BlobFiles(folder.newFolder("blobs")), clock, HubCopies(folder.newFolder(), clock))
        review = Review(db, SEOUL)
    }

    @After
    fun close() = db.close()

    @Test
    fun `decisions made offline wait in the Outbox in order, and their resend after a lost answer is a duplicate`() {
        val accepted = hubHas(suggestion(create("과제 2", "assignment")))
        val dismissed = hubHas(suggestion(create("동아리 박람회", "event")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertEquals(listOf(dismissed, accepted), shown().cards.map { it.suggestion.id })

        hub.once({ it.path == MUTATIONS }, FakeHub.cut)
        assertTrue(review.accept(accepted))
        assertTrue(review.dismiss(dismissed))
        assertEquals(SyncOutcome.HubNotReached, engine().run(false))

        val queued = sent()
        assertEquals(listOf("suggestion.accept" to accepted, "suggestion.dismiss" to dismissed), queued.map { it.op to it.entityId })
        assertEquals(listOf(Review.Decision.Sending, Review.Decision.Sending), shown().cards.map { it.decision })

        hub.loseAnswer { it.path == MUTATIONS }
        assertEquals(SyncOutcome.HubNotReached, engine().run(false))
        assertEquals("accepted", hub.row("suggestion", accepted)!!.getValue("state").jsonPrimitive.content)
        assertEquals(listOf(Review.Decision.Sending, Review.Decision.Sending), shown().cards.map { it.decision })

        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertEquals(queued.map { it.mutationId }, idsSentIn(hub.asked("POST", MUTATIONS).last()))
        val answered = outboxRows().filter { it.entity == "suggestion" }
        assertEquals(listOf(MutationOutcome.DUPLICATE, MutationOutcome.DUPLICATE), answered.map { resultOf(it).result })
        assertEquals(listOf(TransferState.SETTLED.column, TransferState.SETTLED.column), answered.map { it.state })
        val now = shown()
        assertEquals(emptyList<Review.Card>(), now.cards)
        assertEquals(Review.Decision.Accepted(Review.MadeItem("과제 2", ItemKind.ASSIGNMENT)), now.card(accepted)!!.decision)
        assertEquals(Review.Decision.Dismissed, now.card(dismissed)!!.decision)
    }

    @Test
    fun `a decision stored is reported stored when the pass for it cannot be asked for`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertTrue(Review(db, SEOUL) { throw IllegalStateException("no WorkManager") }.accept(id))

        assertEquals(Review.Decision.Sending, shown().card(id)!!.decision)
    }

    @Test
    fun `a decision another device beat shows the Hub's decision once the same pass pulls it`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        hubHas(suggestion(create("과제 2", "assignment"), id = id, state = "dismissed"))

        assertTrue(review.accept(id))
        assertEquals(Review.Decision.Sending, shown().card(id)!!.decision)
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        val row = outboxRows().single { it.entityId == id }
        assertEquals(TransferState.SETTLED.column, row.state)
        assertEquals(MutationOutcome.CONFLICT to listOf("state"), resultOf(row).let { it.result to it.conflictedFields })
        assertEquals(Review.Decision.Dismissed, shown().card(id)!!.decision)
        assertEquals(emptyList<Review.Card>(), shown().cards)
    }

    /** A process before this one may have ended as the cache was read again. */
    @Test
    fun `a card missing before any pull of this process ended is not known to be gone`() = runBlocking {
        val gone = uuid(9, 9)
        val feed = MutableStateFlow(FeedRead.UNKNOWN)
        val review = Review(db, SEOUL, feed)

        assertTrue(review.observe().first().awaits(gone))
        feed.value = FeedRead.WHOLE
        assertFalse(review.observe().first().awaits(gone))
    }

    @Test
    fun `a refused decision shows its reason on the card and is decided again as a new Mutation`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        hub.once({ it.path == MUTATIONS }) { request -> refusingEach(request, "schema") }

        assertTrue(review.accept(id, mapOf(Cell.TITLE to CellValue.Text("과제 2 (고침)"))))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        val refused = sent(TransferState.REJECTED).single()
        assertEquals(listOf(id), shown().cards.map { it.suggestion.id })
        assertEquals(Review.Decision.Refused(RejectReason.SCHEMA, edited = true), shown().card(id)!!.decision)

        assertTrue(review.accept(id))
        val again = sent().single()
        assertNotEquals(refused.mutationId, again.mutationId)
        assertEquals(TransferState.REJECTED.column, outboxRows().single { it.mutationId == refused.mutationId }.state)
        assertEquals(Review.Decision.Sending, shown().card(id)!!.decision)

        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertEquals(listOf(again.mutationId), idsSentIn(hub.asked("POST", MUTATIONS).last()))
        assertEquals(Review.Decision.Accepted(Review.MadeItem("과제 2", ItemKind.ASSIGNMENT)), shown().card(id)!!.decision)
    }

    @Test
    fun `an accept nobody edited goes out without edits, and an edited one carries only the cells changed`() {
        val plain = hubHas(suggestion(create("과제 2", "assignment")))
        val edited = hubHas(suggestion(create("과제 3", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        review.accept(plain)
        review.accept(
            edited,
            mapOf(Cell.TITLE to CellValue.Text("과제 3 (고침)"), Cell.BODY to CellValue.Empty, Cell.DUE_TEXT to CellValue.Text("")),
        )

        val bodies = sent().map { wireJson.parseToJsonElement(it.body).jsonObject }
        assertFalse(bodies[0].toString(), "edits" in bodies[0])
        assertEquals(JsonObject(mapOf("title" to JsonPrimitive("과제 3 (고침)"))), bodies[1]["edits"])
    }

    @Test
    fun `a patch accept takes only the keys its set proposes`() {
        val id = hubHas(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"due_at":{"from":"2026-03-16T14:59:00.000Z","to":"2026-03-23T14:59:00.000Z"}}}""",
                action = "patch_item",
            ),
        )
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertThrows(IllegalArgumentException::class.java) {
            review.accept(id, mapOf(Cell.TITLE to CellValue.Text("과제 2")))
        }
        assertEquals(emptyList<OutboxRow>(), sent())
    }

    @Test
    fun `deciding a card twice queues one Mutation, and a card waiting to be sent takes no other decision`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertTrue(review.accept(id))
        assertFalse(review.accept(id))
        assertFalse(review.dismiss(id))

        assertEquals(listOf("suggestion.accept"), sent().map { it.op })
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertFalse(review.dismiss(id))
        assertEquals(1, outboxRows().count { it.entity == "suggestion" })
    }

    @Test
    fun `making an Item of an unclassified capture takes the capture out of the Inbox at once, and twice makes one`() {
        val capture = hubHas(capture())
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertEquals(listOf(capture), shown().captures.map { it.id })

        val item = review.makeItem(capture, "학생회 공지", ItemKind.ANNOUNCEMENT)!!
        assertNull(review.makeItem(capture, "학생회 공지", ItemKind.ANNOUNCEMENT))

        assertEquals(emptyList<String>(), shown().captures.map { it.id })
        val (create, relate) = sent().map { wireJson.decodeFromString(MutationSerializer, it.body) }
        assertEquals(item, (create as CreateItem).id)
        assertEquals(ItemData(kind = ItemKind.ANNOUNCEMENT, title = "학생회 공지", fields = JsonObject(emptyMap())), create.data)
        assertEquals("item:$item|evidence|capture:$capture", (relate as CreateRelation).id)
        assertEquals(RelationData("item:$item", RelationType.EVIDENCE, "capture:$capture"), relate.data)

        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertEquals(emptyList<String>(), shown().captures.map { it.id })
    }

    @Test
    fun `a capture whose made Item was refused is unclassified again`() {
        val capture = hubHas(capture())
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        review.makeItem(capture, "학생회 공지", ItemKind.ANNOUNCEMENT)
        hub.once({ it.path == MUTATIONS }) { request -> refusingEach(request, "link_target_missing") }

        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(listOf(capture), shown().captures.map { it.id })
    }

    @Test
    fun `an Item is made only of the six kinds a capture can become, and with a title`() {
        val capture = hubHas(capture())
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertThrows(IllegalArgumentException::class.java) { review.makeItem(capture, "과제 2", ItemKind.ASSIGNMENT) }
        assertThrows(IllegalArgumentException::class.java) { review.makeItem(capture, "", ItemKind.NOTE) }
        assertEquals(emptyList<OutboxRow>(), sent())
    }

    @Test
    fun `a suggestion of an action or with a Locator kind this build does not know is only dismissed`() {
        val action = hubHas(suggestion("""{"ids":["$ITEM"]}""", action = "merge_items"))
        val locator = hubHas(suggestion(create("메모", "note"), evidence = """[{"v":1,"kind":"hologram_frame","blob":"$SHA","frame":3}]"""))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(listOf(null, null), shown().cards.map { it.form })
        assertThrows(IllegalArgumentException::class.java) { review.accept(action) }
        assertThrows(IllegalArgumentException::class.java) { review.accept(locator) }
        assertEquals(emptyList<OutboxRow>(), sent())

        assertTrue(review.dismiss(action))
        assertTrue(review.dismiss(locator))
        assertEquals(listOf("suggestion.dismiss", "suggestion.dismiss"), sent().map { it.op })
    }

    @Test
    fun `a card whose conflicting pair was accepted says so, and accepting it decides only itself`() {
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        hubHas(suggestion(create("시험 3월 20일", "note"), id = first, conflictsWith = second))
        hubHas(suggestion(create("시험 3월 27일", "note"), id = second, conflictsWith = first))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertEquals(listOf(false, false), shown().cards.map { it.pairAccepted })

        review.accept(second)
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(listOf(first), shown().cards.map { it.suggestion.id })
        assertEquals(true, shown().card(first)!!.pairAccepted)
        assertEquals(Review.Decision.Open, shown().card(first)!!.decision)
        assertEquals(listOf("suggestion.accept" to second), outboxRows().map { it.op to it.entityId })
    }

    @Test
    fun `a decision the Hub applied stays locked while its pull has not come`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertTrue(review.accept(id))
        store.onResults(listOf(MutationResult(sent().single().mutationId, MutationOutcome.APPLIED)))

        assertEquals(TransferState.ACKED.column, outboxRows().single { it.entityId == id }.state)
        assertEquals(Review.Decision.Sending, shown().card(id)!!.decision)
        assertFalse(review.dismiss(id))

        hub.once({ it.path == CHANGES }, FakeHub.cut)
        assertEquals(SyncOutcome.HubNotReached, engine().run(false))

        assertEquals(TransferState.PULLING.column, outboxRows().single { it.entityId == id }.state)
        assertEquals(Review.Decision.Sending, shown().card(id)!!.decision)
        assertFalse(review.dismiss(id))
        assertEquals(1, outboxRows().count { it.entity == "suggestion" })
    }

    @Test
    fun `a capture made into an Item stays out of the Inbox while the pull has not come`() {
        val capture = hubHas(capture())
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        review.makeItem(capture, "학생회 공지", ItemKind.ANNOUNCEMENT)
        hub.once({ it.path == CHANGES }, FakeHub.cut)
        assertEquals(SyncOutcome.HubNotReached, engine().run(false))

        assertEquals(emptyList<String>(), shown().captures.map { it.id })
        assertNull(review.makeItem(capture, "학생회 공지", ItemKind.ANNOUNCEMENT))
    }

    @Test
    fun `a refused decision shows the Hub's decision once another device decided`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        hub.once({ it.path == MUTATIONS }) { request -> refusingEach(request, "schema") }
        assertTrue(review.accept(id))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        hubHas(suggestion(create("과제 2", "assignment"), id = id, state = "dismissed"))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(Review.Decision.Dismissed, shown().card(id)!!.decision)
        assertFalse(review.accept(id))
    }

    @Test
    fun `a decision answered conflict on state stays locked until the pull brings the Hub's decision`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        hubHas(suggestion(create("과제 2", "assignment"), id = id, state = "dismissed"))

        assertTrue(review.accept(id))
        hub.once({ it.path == CHANGES }, FakeHub.cut)
        assertEquals(SyncOutcome.HubNotReached, engine().run(false))

        assertEquals(TransferState.SETTLED.column, outboxRows().single { it.entityId == id }.state)
        assertEquals(Review.Decision.Sending, shown().card(id)!!.decision)
        assertFalse(review.dismiss(id))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertEquals(Review.Decision.Dismissed, shown().card(id)!!.decision)
    }

    @Test
    fun `a pair shows accepted while this device's accept is on its way, and not while a dismiss is`() {
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val third = UUID.randomUUID().toString()
        hubHas(suggestion(create("시험 3월 20일", "note"), id = first, conflictsWith = second))
        hubHas(suggestion(create("시험 3월 27일", "note"), id = second, conflictsWith = first))
        hubHas(suggestion(create("시험 4월 3일", "note"), id = third, conflictsWith = first))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        review.accept(second)
        review.dismiss(first)

        assertEquals(true, shown().card(first)!!.pairAccepted)
        assertEquals(false, shown().card(third)!!.pairAccepted)
    }

    @Test
    fun `a card whose Suggestion left the cache takes no decision`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        store.epochChanged(OTHER_EPOCH)

        assertFalse(review.accept(id))
        assertFalse(review.dismiss(id))
        assertEquals(emptyList<OutboxRow>(), sent())
    }

    @Test
    fun `a capture is made into an Item of each of the six kinds`() {
        val kinds = listOf(ItemKind.ANNOUNCEMENT, ItemKind.COURSE, ItemKind.EVENT, ItemKind.NOTE, ItemKind.OPPORTUNITY, ItemKind.ORGANIZATION)
        val captures = kinds.map { hubHas(capture()) }
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        val made = kinds.zip(captures).map { (kind, capture) -> kind to review.makeItem(capture, "항목", kind) }

        val created = sent().map { wireJson.decodeFromString(MutationSerializer, it.body) }.filterIsInstance<CreateItem>()
        assertEquals(made.map { (kind, id) -> id to kind }, created.map { it.id to it.data.kind })
        assertEquals(emptyList<String>(), shown().captures.map { it.id })
    }

    @Test
    fun `a title of spaces alone makes no Item`() {
        val capture = hubHas(capture())
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertThrows(IllegalArgumentException::class.java) { review.makeItem(capture, "  ", ItemKind.NOTE) }
        assertEquals(emptyList<OutboxRow>(), sent())
    }

    @Test
    fun `dismissing what another device dismissed is applied, and a decision on a Suggestion the Hub no longer holds is refused as deleted`() {
        val dismissed = hubHas(suggestion(create("과제 2", "assignment")))
        val gone = hubHas(suggestion(create("과제 3", "assignment")))
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        hubHas(suggestion(create("과제 2", "assignment"), id = dismissed, state = "dismissed"))
        hub.remove("suggestion", gone)

        assertTrue(review.dismiss(dismissed))
        assertTrue(review.accept(gone))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        val answers = outboxRows().filter { it.entity == "suggestion" }.associate { it.entityId to resultOf(it) }
        assertEquals(MutationOutcome.APPLIED, answers.getValue(dismissed).result)
        assertEquals(MutationOutcome.REJECTED to RejectReason.DELETED, answers.getValue(gone).let { it.result to it.reason })
        assertEquals(Review.Decision.Dismissed, shown().card(dismissed)!!.decision)
        assertNull(shown().card(gone))
    }

    @Test
    fun `an accept with a change the form judges invalid is refused and queues nothing`() {
        val id = hubHas(suggestion("""{"kind":"event","title":"동아리 박람회","fields":{}}"""))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertThrows(IllegalArgumentException::class.java) {
            review.accept(id, mapOf(Cell.URL to CellValue.Text("example.com")))
        }
        assertEquals(emptyList<OutboxRow>(), sent())
    }

    @Test
    fun `a card carries what the current snapshot its web_snapshot Locator rests on was fetched as`() {
        val page = "https://club.example.invalid/notice"
        hub.write("artifact", OLD_SNAPSHOT, snapshot(OLD_SNAPSHOT, "https://club.example.invalid/old", "2026-03-01T00:00:00.000Z"))
        hub.write("artifact", NEW_SNAPSHOT, snapshot(NEW_SNAPSHOT, page, "2026-03-02T00:00:00.000Z"))
        val id = hubHas(suggestion(create("동아리 공지", "note"), evidence = """[{"v":1,"kind":"web_snapshot","blob":"$SHA","url":"$page"}]"""))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(
            mapOf(SHA to Snapshot(page, "text/html", Instant.parse("2026-03-02T00:00:00Z"))),
            shown().card(id)!!.snapshots,
        )
    }

    @Test
    fun `a card carries the snapshot a doc_path Locator on a web page rests on, so its excerpt is asked`() {
        val page = "https://club.example.invalid/notice"
        hub.write("artifact", NEW_SNAPSHOT, snapshot(NEW_SNAPSHOT, page, "2026-03-02T00:00:00.000Z"))
        hub.write("artifact", NEW_EXTRACTION, extraction(NEW_EXTRACTION, BODY, "2026-03-02T00:00:01.000Z"))
        val id = hubHas(
            suggestion(
                create("동아리 공지", "note"),
                evidence = """[{"v":1,"kind":"doc_path","blob":"$SHA","heading_path":["모집 안내"],"block_index":0}]""",
            ),
        )
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        val card = shown().card(id)!!

        assertEquals(mapOf(SHA to Snapshot(page, "text/html", Instant.parse("2026-03-02T00:00:00Z"))), card.snapshots)
        assertEquals(
            Excerpts.Ask(SHA, Excerpts.Extraction(NEW_EXTRACTION, BODY), Locator.DocPath(1, SHA, listOf("모집 안내"), 0)),
            Excerpts.ask(card.suggestion.locators().single(), card.snapshots, card.extractions),
        )
    }

    @Test
    fun `a card carries the current extraction of the page its evidence rests on, the newer of two`() {
        hub.write("artifact", NEW_SNAPSHOT, snapshot(NEW_SNAPSHOT, "https://club.example.invalid/notice", "2026-03-02T00:00:00.000Z"))
        hub.write("artifact", OLD_EXTRACTION, extraction(OLD_EXTRACTION, "cd".repeat(32), "2026-03-01T00:00:01.000Z"))
        hub.write("artifact", NEW_EXTRACTION, extraction(NEW_EXTRACTION, BODY, "2026-03-02T00:00:01.000Z"))
        val id = hubHas(suggestion(create("동아리 공지", "note"), evidence = """[{"v":1,"kind":"web_snapshot","blob":"$SHA","url":"https://club.example.invalid/notice"}]"""))
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(mapOf(SHA to Excerpts.Extraction(NEW_EXTRACTION, BODY)), shown().card(id)!!.extractions)
    }

    @Test
    fun `an accept of a patch that would leave its Item ending before it starts is not queued`() {
        val item = "5d1e7a2c-3b4f-4a6d-8e9f-0a1b2c3d4e5f"
        hub.write(
            "item",
            item,
            wireJson.parseToJsonElement(
                """{"id":"$item","kind":"event","schema_version":1,"title":"동아리 박람회",
                    "starts_at":"2026-03-09T01:00:00.000Z","ends_at":"2026-03-09T03:00:00.000Z","fields":{},"rev":1}""",
            ).jsonObject,
        )
        val id = hubHas(
            suggestion(
                """{"entity":"item","id":"$item","set":{"starts_at":{"from":"2026-03-09T01:00:00.000Z","to":"2026-03-09T01:30:00.000Z"}}}""",
                action = "patch_item",
            ),
        )
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(
            Edits.Invalid(Cell.STARTS_AT, EditRule.RANGE_ORDER),
            shown().card(id)!!.form!!.edits(mapOf(Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-03-09"), LocalTime.parse("13:00")))),
        )
        assertThrows(IllegalArgumentException::class.java) {
            review.accept(id, mapOf(Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-03-09"), LocalTime.parse("13:00"))))
        }
        assertEquals(emptyList<OutboxRow>(), sent())
    }

    @Test
    fun `a capture classified only through its blob, or as the from of a cached or queued relation, is not made into an Item`() {
        val viaBlob = uuid(901, 1)
        val viaFrom = uuid(902, 1)
        val viaQueuedFrom = uuid(904, 1)
        val sha = "%064x".format(901)
        val other = "item:${uuid(903, 3)}"
        cache("capture", viaBlob, capture(viaBlob))
        cache("capture", viaFrom, capture(viaFrom, minute = 1))
        cache("attachment", uuid(901, 2), """{"id":"${uuid(901, 2)}","capture_id":"$viaBlob","blob_sha256":"$sha","role":"photo","cloud_policy":"local_only"}""")
        cache("relation", "$other|evidence|blob:$sha", """{"id":"$other|evidence|blob:$sha","from":"$other","type":"evidence","to":"blob:$sha"}""")
        cache("relation", "capture:$viaFrom|about|$other", """{"id":"capture:$viaFrom|about|$other","from":"capture:$viaFrom","type":"about","to":"$other"}""")
        cache("capture", viaQueuedFrom, capture(viaQueuedFrom, minute = 2))
        val queued = RelationData("capture:$viaQueuedFrom", RelationType.ABOUT, other)
        db.enqueue(CreateRelation(UUID.randomUUID().toString(), "${queued.from}|about|${queued.to}", queued), TransferState.PENDING)

        assertEquals(emptyList<String>(), shown().captures.map { it.id })
        assertNull(review.makeItem(viaBlob, "메모", ItemKind.NOTE))
        assertNull(review.makeItem(viaFrom, "메모", ItemKind.NOTE))
        assertNull(review.makeItem(viaQueuedFrom, "메모", ItemKind.NOTE))
    }

    @Test
    fun `a capture made into an Item stays out of the Inbox once the Hub applied it, before the pull begins`() {
        val capture = hubHas(capture())
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        review.makeItem(capture, "학생회 공지", ItemKind.ANNOUNCEMENT)
        store.onResults(sent().map { MutationResult(it.mutationId, MutationOutcome.APPLIED) })

        assertEquals(setOf(TransferState.ACKED.column), outboxRows().map { it.state }.toSet())
        assertEquals(emptyList<String>(), shown().captures.map { it.id })
        assertNull(review.makeItem(capture, "학생회 공지", ItemKind.ANNOUNCEMENT))
    }

    @Test
    fun `a patch accept that lost every key stays locked until the pull`() {
        val id = hubHas(
            suggestion(
                """{"entity":"item","id":"$ITEM","set":{"due_at":{"from":"2026-03-10T14:59:00.000Z","to":"2026-03-23T14:59:00.000Z"}}}""",
                action = "patch_item",
            ),
        )
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        assertTrue(review.accept(id))
        store.onResults(
            listOf(
                MutationResult(
                    sent().single().mutationId,
                    MutationOutcome.CONFLICT,
                    appliedFields = emptyList(),
                    conflictedFields = listOf("due_at"),
                    conflictRecordIds = listOf(UUID.randomUUID().toString()),
                ),
            ),
        )

        assertEquals(TransferState.SETTLED.column, outboxRows().single { it.entityId == id }.state)
        assertEquals(Review.Decision.Sending, shown().card(id)!!.decision)
        assertFalse(review.dismiss(id))
    }

    @Test
    fun `a carry of handwriting says how many pages go and how many have some there, again as the layers change`() {
        val (old, new, slides) = Triple("0a".repeat(32), "0b".repeat(32), "0c".repeat(32))
        val proposed = """{"from":"$old","to":"$new"}"""
        val id = UUID.randomUUID().toString()
        cache("suggestion", id, suggestion(proposed, action = "carry_ink", id = id))
        assertEquals(Review.Carry(null, null, pages = 0, met = 0), shown().card(id)!!.carry)

        val rows = listOf(
            HubRows.attachment(801, 800, old, "file", "week3.pdf"), HubRows.attachment(802, 800, slides, "file", "week3.pptx"),
            HubRows.artifact(803, "rendition", "blob:$slides", new, "2026-03-02T05:00:00.000Z"),
            HubRows.layer(811, old, 1, BODY), HubRows.layer(812, old, 1, BODY), HubRows.layer(813, old, 2, BODY),
            HubRows.layer(814, old, 3, BODY, ink = false), HubRows.layer(815, old, 4, BODY, adoptedBy = 811),
            HubRows.layer(816, old, 5, BODY), HubRows.layer(817, new, 2, BODY), HubRows.layer(818, new, 5, BODY, ink = false),
            HubRows.layer(819, new, 9, BODY),
        )
        runBlocking {
            val seen = async(Dispatchers.IO) {
                review.observe().first { it.card(id)!!.carry == Review.Carry("week3.pdf", "week3.pptx", pages = 3, met = 1) }
            }
            rows.forEach(db.cache()::put)
            withTimeout(10_000) { seen.await() }
        }

        assertTrue(review.accept(id))
        assertNull((wireJson.decodeFromString(MutationSerializer, sent().single().body) as AcceptSuggestion).edits)
        val card = shown().card(id)!!
        assertEquals(Review.Decision.Sending, card.decision)
        assertNull(card.acceptedItemId)
    }

    @Test
    fun `the Inbox is read off the main thread, and a card read from it touches no database`() {
        val id = hubHas(suggestion(create("과제 2", "assignment")))
        val strict = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).build()
        try {
            val strictReview = Review(strict, SEOUL)
            runBlocking(Dispatchers.IO) {
                val client = HubClient(URL, FakeHub.HUB_ID, FakeHub.TOKEN, OkHttpClient.Builder().addInterceptor(hub).build())
                val engine = SyncEngine(SyncStore(strict, BlobFiles(folder.newFolder("strict")), clock, HubCopies(folder.newFolder(), clock)), client, clock, "0.1.0")
                assertEquals(SyncOutcome.Synced(), engine.run(false))
                assertTrue(strictReview.accept(id))
                assertEquals(SyncOutcome.Synced(), engine.run(false))
            }

            val shown = runBlocking { strictReview.observe().first() }

            assertEquals(Review.Decision.Accepted(Review.MadeItem("과제 2", ItemKind.ASSIGNMENT)), shown.card(id)!!.decision)
        } finally {
            strict.close()
        }
    }

    @Test
    fun `the Inbox of a large cache is computed from its rows, and the time is printed`() {
        val (captures, suggestions) = 10_000 to 1_000
        db.inTransaction {
            repeat(captures) { n ->
                val capture = uuid(n, 1)
                val attachment = uuid(n, 2)
                val sha = "%064x".format(n)
                cache("capture", capture, capture(capture, minute = n))
                cache("attachment", attachment, """{"id":"$attachment","capture_id":"$capture","blob_sha256":"$sha","role":"photo","cloud_policy":"local_only"}""")
                cache("item", uuid(n, 3), """{"id":"${uuid(n, 3)}","kind":"note","schema_version":1,"title":"메모 $n","fields":{},"rev":$n}""")
                val artifact = uuid(n, 5)
                cache(
                    "artifact",
                    artifact,
                    if (n % 5 == 0) {
                        """{"id":"$artifact","artifact_type":"web_snapshot","subject_ref":"capture:$capture","job_key":"$sha",
                            "pipeline_version":"1","input_hashes":[],"content_blob":"$sha","created_at":"2026-03-02T00:00:00.000Z",
                            "fetched":{"final_url":"https://club.example.invalid/$n","media_type":"text/html"}}"""
                    } else {
                        """{"id":"$artifact","artifact_type":"extraction","subject_ref":"blob:$sha","job_key":"$sha",
                            "pipeline_version":"1","input_hashes":["$sha"],"content_blob":"$sha","created_at":"2026-03-02T00:00:00.000Z"}"""
                    },
                )
                if (n % 2 == 0) {
                    repeat(6) { k ->
                        val to = if (k % 2 == 0) "capture:$capture" else "blob:$sha"
                        val from = "item:${uuid(n, 10 + k)}"
                        cache("relation", "$from|about|$to", """{"id":"$from|about|$to","from":"$from","type":"about","to":"$to"}""")
                    }
                }
            }
            repeat(suggestions) { n ->
                val id = uuid(n, 4)
                val evidence = if (n % 2 == 0) """[{"v":1,"kind":"web_snapshot","blob":"${"%064x".format(5 * n)}","url":"https://club.example.invalid/${5 * n}"}]""" else "[]"
                cache("suggestion", id, suggestion(create("과제 $n", "note"), id = id, state = if (n % 4 == 0) "dismissed" else "open", evidence = evidence))
            }
        }

        val times = (1..5).map {
            val started = System.nanoTime()
            val shown = shown()
            val millis = (System.nanoTime() - started) / 1_000_000
            assertEquals(captures / 2, shown.captures.size)
            assertEquals(suggestions * 3 / 4, shown.cards.size)
            assertEquals(suggestions / 4, shown.cards.count { it.snapshots.isNotEmpty() })
            millis
        }

        val reads = (1..5).map {
            val started = System.nanoTime()
            db.outbox().reviewLayers()
            (System.nanoTime() - started) / 1_000_000
        }

        val checks = (1..5).map {
            val started = System.nanoTime()
            assertNull(review.makeItem(uuid(2 * it, 1), "메모", ItemKind.NOTE))
            (System.nanoTime() - started) / 1_000_000
        }

        val makes = (1..5).map {
            val started = System.nanoTime()
            assertNotNull(review.makeItem(uuid(2 * it + 1, 1), "메모", ItemKind.NOTE))
            (System.nanoTime() - started) / 1_000_000
        }

        println(
            "Inbox from cache rows (10000 captures, 10000 attachments, 30000 relations, 1000 suggestions, 10000 items, " +
                "10000 artifacts of which 2000 web_snapshot): ${times.joinToString(" ")} ms",
        )
        println("of which reading the rows from SQLite: ${reads.joinToString(" ")} ms")
        println("makeItem's check of a classified Capture: ${checks.joinToString(" ")} ms")
        println("makeItem of an unclassified Capture, every anchor missed, its two writes included: ${makes.joinToString(" ")} ms")
    }

    /** An extraction of the page [SHA] whose body is [body]. */
    private fun extraction(id: String, body: String, createdAt: String): JsonObject = wireJson.parseToJsonElement(
        """{"id":"$id","artifact_type":"extraction","subject_ref":"blob:$SHA","job_key":"${"34".repeat(32)}","pipeline_version":"1",
            "input_hashes":["$SHA"],"content_blob":"$body","created_at":"$createdAt"}""",
    ).jsonObject

    private fun snapshot(id: String, finalUrl: String, createdAt: String): JsonObject = wireJson.parseToJsonElement(
        """{"id":"$id","artifact_type":"web_snapshot","subject_ref":"capture:$ITEM","job_key":"$SHA","pipeline_version":"1",
            "input_hashes":[],"content_blob":"$SHA","created_at":"$createdAt","fetched":{"final_url":"$finalUrl","media_type":"text/html"}}""",
    ).jsonObject

    private fun engine(): SyncEngine {
        val client = HubClient(URL, FakeHub.HUB_ID, FakeHub.TOKEN, OkHttpClient.Builder().addInterceptor(hub).build())
        return SyncEngine(store, client, clock, "0.1.0")
    }

    private fun shown(): Review.Shown = runBlocking { review.observe().first() }

    private fun outboxRows(): List<OutboxRow> = db.outbox().inStates(TransferState.entries.map { it.column })

    private fun sent(state: TransferState = TransferState.PENDING): List<OutboxRow> = db.outbox().inState(state.column)

    private fun resultOf(row: OutboxRow): MutationResult = wireJson.decodeFromString(MutationResult.serializer(), row.result!!)

    private fun idsSentIn(asked: FakeHub.Asked): List<String> =
        asked.json().getValue("mutations").jsonArray.map { it.jsonObject.getValue("mutation_id").jsonPrimitive.content }

    private fun refusingEach(request: okhttp3.Request, reason: String): okhttp3.Response {
        val text = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val ids = wireJson.parseToJsonElement(text).jsonObject.getValue("mutations").jsonArray
            .map { it.jsonObject.getValue("mutation_id").jsonPrimitive.content }
        val results = buildJsonArray {
            for (id in ids) {
                add(
                    buildJsonObject {
                        put("mutation_id", id)
                        put("result", "rejected")
                        put("reason", reason)
                    },
                )
            }
        }
        return hub.response(request, 200, buildJsonObject { put("results", results) }.toString())
    }

    private fun hubHas(row: String): String {
        val json = wireJson.parseToJsonElement(row).jsonObject
        val id = json.getValue("id").jsonPrimitive.content
        hub.write(if ("action" in json) "suggestion" else "capture", id, json)
        return id
    }

    private fun cache(entity: String, id: String, data: String) = db.cache().put(CachedRow(entity, id, ++rev, data))

    private var rev = 0L

    private fun uuid(n: Int, part: Int) = "%08x-%04x-4000-8000-%012x".format(n, part, n)

    private fun create(title: String, kind: String): String =
        when (kind) {
            "assignment" -> """{"kind":"assignment","title":"$title","due_at":"2026-03-16T14:59:00.000Z","fields":{"course_id":"$ITEM"}}"""
            else -> """{"kind":"$kind","title":"$title","fields":{}}"""
        }

    private fun suggestion(
        proposed: String,
        action: String = "create_item",
        id: String = UUID.randomUUID().toString(),
        state: String = "open",
        evidence: String = "[]",
        conflictsWith: String? = null,
    ): String {
        val pair = conflictsWith?.let { ""","conflicts_with":["$it"]""" }.orEmpty()
        return """{"id":"$id","source_artifact_id":"$ARTIFACT","action":"$action","proposed":$proposed,"evidence":$evidence,
            "fingerprint":"$SHA","state":"$state"$pair}"""
    }

    private fun capture(id: String = UUID.randomUUID().toString(), minute: Int = 0): String =
        """{"id":"$id","device_id":"${FakeHub.DEVICE_ID}","created_at":"${Instant.parse("2026-03-02T00:00:00Z").plusSeconds(60L * minute)}","origin":{"type":"manual"}}"""
            .replace("Z\"", ".000Z\"")

    private companion object {
        val URL = "http://hub.test/".toHttpUrl()
        val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
        const val MUTATIONS = "/v1/mutations"
        const val CHANGES = "/v1/changes"
        const val OLD_SNAPSHOT = "1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081"
        const val NEW_SNAPSHOT = "2c3d4e5f-6071-4829-8b3c-4d5e6f708192"
        const val OLD_EXTRACTION = "3d4e5f60-7182-4930-9c4d-5e6f70819203"
        const val NEW_EXTRACTION = "4e5f6071-8293-4a41-8d5e-6f7081920314"
        val BODY = "ab".repeat(32)
        const val OTHER_EPOCH = "3f2c1b0a-9e8d-4c7b-a6f5-e4d3c2b1a090"
        const val ARTIFACT = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
        const val ITEM = "16fd2706-8baf-433b-82eb-8c7fada847da"
        const val SHA = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
    }
}
