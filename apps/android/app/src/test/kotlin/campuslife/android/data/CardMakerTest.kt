package campuslife.android.data

import android.content.Context
import android.database.SQLException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.data.CardMaker.Card
import campuslife.android.data.CardMaker.Refusal
import campuslife.android.data.SyncStoreTest.MovingClock
import campuslife.android.ui.LecturesRig.Companion.block
import campuslife.android.ui.LecturesRig.Companion.body
import campuslife.android.ui.LecturesRig.Companion.page
import campuslife.wire.ArtifactBody
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.CreateItem
import campuslife.wire.EntityName
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.RejectReason
import campuslife.wire.wireJson
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The cards this phone makes of a note's questions, and how it knows which are made (#236 decisions 1-7). */
@RunWith(AndroidJUnit4::class)
class CardMakerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var db: CampusLifeDatabase
    private lateinit var items: UserData
    private lateinit var sync: SyncStore
    private lateinit var maker: CardMaker
    private var wrote = 0

    @Before
    fun open() {
        val clock = MovingClock(Instant.parse("2026-03-04T01:00:00Z"))
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        items = UserData(db)
        sync = SyncStore(db, BlobFiles(folder.newFolder()), clock, HubCopies(folder.newFolder(), clock))
        sync.knowHub(HUB, EPOCH)
        maker = CardMaker(db, items, sync.feed) { wrote++ }
        pull(HubRows.course(5, "자료구조"), HubRows.lecture(1, "3주차", course = 5), HubRows.note(41, 1, BODY))
    }

    @After
    fun close() = db.close()

    @Test
    fun `a card made is one create in the Outbox, of the question, its block, its note and the course now, and is made at once`() {
        pull(HubRows.course(6, "알고리즘"), HubRows.lecture(1, "3주차", course = 6))

        assertEquals(1, maker.make(NOTE, QUIZ).size)

        val data = create(pending().single()).data
        assertEquals("덱은?", data.title)
        assertEquals("양 끝이다.", data.body)
        val fields = """{"forked_from_artifact":"${id(41)}","forked_from_block":"$QUIZ","course_id":"${id(6)}",
            "refs":[{"key":"1","locators":[${page("ab".repeat(32), 7)}]}],"mcq":{"choices":["O(1)","O(n)"],"answer":0}}"""
        assertEquals(wireJson.parseToJsonElement(fields), wireJson.parseToJsonElement(data.fields.toString()))
        assertEquals(1, wrote)
        assertEquals(Card.Made(unsent = true), cards().of[QUIZ])
        assertEquals(Card.Unmade(), cards().of[STACK])
    }

    @Test
    fun `a block that makes no card has none to tell of`() {
        assertEquals(setOf(STACK, QUIZ, AGAIN, QUEUE), cards().of.keys)
        assertEquals(emptyList<CardMaker.Made>(), maker.make(NOTE, "p"))
        assertEquals(emptyList<CardMaker.Made>(), maker.make(NOTE, "bad"))
        assertEquals(0, pending().size)
    }

    @Test
    fun `two presses at one moment, on two threads, make one card`() {
        val threads = Executors.newFixedThreadPool(2)
        try {
            val both = threads.invokeAll(List(2) { Callable { maker.make(NOTE, STACK) } }).map { it.get().size }

            assertEquals(listOf(0, 1), both.sorted())
            assertEquals(1, pending().size)
        } finally {
            threads.shutdown()
        }
    }

    @Test
    fun `a question asked twice in the note is one card, whichever is pressed, and all that are left make one of each`() {
        assertEquals(3, cards().left)
        maker.make(NOTE, AGAIN)
        assertEquals(listOf(Card.Made(unsent = true), Card.Made(unsent = true)), listOf(STACK, AGAIN).map(cards().of::get))
        assertEquals(2, cards().left)
        assertEquals(0, maker.make(NOTE, STACK).size)

        assertEquals(2, maker.make(NOTE).size)

        assertEquals(listOf(AGAIN, QUIZ, QUEUE), pending().map(::blockOf))
        assertEquals(0, cards().left)
        assertEquals(0, maker.make(NOTE).size)
        assertEquals(2, wrote)
    }

    @Test
    fun `a card of another device is made, edited too, and one in the trash can be made again`() {
        val edited = card(60, "고친 질문", STACK)
        pull(edited)
        assertEquals(Card.Made(unsent = false), cards().of[STACK])
        assertEquals(0, maker.make(NOTE, AGAIN).size)

        pull(edited.copy(rev = 2, data = edited.data.dropLast(1) + ""","deleted_at":"2026-03-04T00:00:00.000Z"}"""))

        assertEquals(Card.Unmade(), cards().of[STACK])
        assertEquals(1, maker.make(NOTE, STACK).size)
    }

    @Test
    fun `a card the Hub took is no longer unsent, and one made stays after the process ends`() {
        maker.make(NOTE, STACK)
        val next = CardMaker(db, UserData(db), sync.feed)
        assertEquals(Card.Made(unsent = true), runBlocking { next.observe(NOTE).first() }.of[STACK])

        sync.onResults(listOf(MutationResult(pending().single().mutationId, MutationOutcome.APPLIED)))

        assertEquals(Card.Made(unsent = false), cards().of[STACK])
    }

    @Test
    fun `a card the Hub refused shows why on its question, and is made again as another Mutation in its place`() {
        maker.make(NOTE, STACK)
        val refused = pending().single()
        refuse(refused, RejectReason.SCHEMA)
        assertEquals(List(2) { Card.Unmade(Refusal(RejectReason.SCHEMA)) }, listOf(STACK, AGAIN).map(cards().of::get))
        assertEquals(3, cards().left)

        assertEquals(1, maker.make(NOTE, AGAIN).size)

        assertEquals(Card.Made(unsent = true), cards().of[STACK])
        assertNotEquals("the Hub answers a Mutation it refused as it did", refused.mutationId, pending().single().mutationId)
        // Moved to another Hub, the one refused would go there beside the one in its place.
        assertEquals(emptyList<OutboxRow>(), rejected())
    }

    @Test
    fun `all that are left include one refused, and leave what else was refused alone`() {
        maker.make(NOTE, QUIZ)
        items.create(ItemData(kind = ItemKind.COURSE, title = "운영체제", fields = JsonObject(emptyMap())))
        val (quiz, course) = pending()
        refuse(quiz, null)
        refuse(course, RejectReason.SCHEMA)
        assertEquals(Card.Unmade(Refusal(null)), cards().of[QUIZ])

        assertEquals(3, maker.make(NOTE).size)

        assertEquals(listOf(course.seq), rejected().map { it.seq })
    }

    /** SyncStore.refuse: the Hub refused the batch for this one, and gave no result. */
    @Test
    fun `a card that cannot be sent is refused with no reason`() {
        maker.make(NOTE, STACK)
        sync.refuse(pending().single().mutationId)

        assertEquals(Card.Unmade(Refusal(null)), cards().of[STACK])
    }

    @Test
    fun `nothing is made while the feed is not here to its end`() {
        sync.epochChanged(OTHER_EPOCH)
        pull(HubRows.lecture(1, "3주차"), HubRows.note(41, 1, BODY), epoch = OTHER_EPOCH, more = true)
        assertEquals(FeedRead.AGAIN, sync.feed.value)
        assertEquals(0, maker.make(NOTE).size)

        pull(epoch = OTHER_EPOCH)

        assertEquals(3, maker.make(NOTE).size)
    }

    @Test
    fun `nothing is made of a note that is not the current one`() {
        pull(HubRows.note(42, 1, "c2".repeat(32), "2026-03-03T05:00:00.000Z"))

        assertEquals(0, maker.make(NOTE).size)
        assertEquals(0, pending().size)
    }

    @Test
    fun `nothing is made for a session in the trash, or gone`() {
        pull(HubRows.lecture(1, "3주차", course = 5, deleted = true))
        assertEquals(0, maker.make(NOTE).size)
        db.cache().remove("item", id(1))
        assertEquals(0, maker.make(NOTE).size)
        assertEquals(0, pending().size)
        assertEquals(0, wrote)
    }

    @Test
    fun `cards taken back go to the trash, all of one press, and can be made again`() {
        val made = maker.make(NOTE)

        assertEquals(0, maker.takeBack(made))

        assertEquals(List(3) { "create" } + List(3) { "delete" }, pending().map { it.op })
        assertEquals(made.map { it.id }, pending().drop(3).map { it.entityId })
        assertEquals(3, cards().left)
        assertEquals(2, wrote)
        assertEquals(1, maker.make(NOTE, STACK).size)
    }

    /** The Hub sends the card back as it was made, with what it adds to a row. */
    @Test
    fun `a card the Hub sent back unchanged is taken back`() {
        val made = maker.make(NOTE, QUIZ)
        val row = pending().single()
        sync.onResults(listOf(MutationResult(row.mutationId, MutationOutcome.APPLIED)))
        pull(sent(row))
        assertEquals(TransferState.SETTLED.column, db.outbox().byMutationId(row.mutationId)?.state)

        assertEquals(0, maker.takeBack(made))

        assertEquals(listOf("delete"), pending().map { it.op })
    }

    /** The Hub applies a delete whatever it is of (user_data.py), so what is known here to have changed is not sent one. */
    @Test
    fun `a card edited or recalled on another device since is not taken back`() {
        val made = maker.make(NOTE)
        val rows = pending()
        sync.onResults(rows.map { MutationResult(it.mutationId, MutationOutcome.APPLIED) })
        pull(sent(rows[0], title = "고친 질문"), sent(rows[1]), sent(rows[2]))
        db.cache().put(CachedRow("recall", id(70), 1, """{"id":"${id(70)}","item_id":"${rows[1].entityId}","rating":"good","at":"2026-03-04T01:00:00.000Z"}"""))

        assertEquals(2, maker.takeBack(made))

        assertEquals(listOf(rows[2].entityId), pending().map { it.entityId })
        assertEquals(1, cards().left)
    }

    @Test
    fun `a card another device put in the trash since is taken back already, and none is said to stay`() {
        val made = maker.make(NOTE, STACK)
        val row = pending().single()
        sync.onResults(listOf(MutationResult(row.mutationId, MutationOutcome.APPLIED)))
        val trashed = sent(row)
        pull(trashed.copy(data = trashed.data.dropLast(1) + ""","deleted_at":"2026-03-04T01:00:00.000Z"}"""))

        assertEquals(0, maker.takeBack(made))

        assertEquals(emptyList<OutboxRow>(), pending())
    }

    @Test
    fun `a card refused before it is taken back leaves nothing to send or to tell of`() {
        val made = maker.make(NOTE, STACK)
        refuse(pending().single(), RejectReason.SCHEMA)

        assertEquals(0, maker.takeBack(made))

        assertEquals(0, db.outbox().inStates(listOf("pending", "rejected")).size)
        assertEquals(Card.Unmade(), cards().of[STACK])
    }

    @Test
    fun `a card refused after it was taken back is not told of`() {
        val made = maker.make(NOTE, STACK)
        val create = pending().single()
        maker.takeBack(made)

        refuse(create, RejectReason.SCHEMA)

        assertEquals(Card.Unmade(), cards().of[STACK])
    }

    @Test
    fun `a card taken back before the Hub refused it goes to no other Hub, and is not told of once its delete is forgotten`() {
        val made = maker.make(NOTE, STACK)
        val create = pending().single()
        maker.takeBack(made)
        val delete = pending().single { it.op == "delete" }
        refuse(create, RejectReason.SCHEMA)
        sync.onResults(listOf(MutationResult(delete.mutationId, MutationOutcome.APPLIED)))
        pull()

        db.outbox().forget(Long.MAX_VALUE)
        assertEquals(Card.Unmade(), cards().of[STACK])

        sync.changeHub()
        assertEquals(emptyList<OutboxRow>(), pending())
    }

    /** What the build before #261 left of a card taken back: both answered, and nothing more to send whose answer would clear it. */
    @Test
    fun `a card taken back that an earlier build left refused is not told of once a pull ends`() {
        leftRefused()

        pull()

        assertEquals(Card.Unmade(), cards().of[STACK])
        assertEquals(emptyList<OutboxRow>(), rejected())
    }

    @Test
    fun `a card taken back that an earlier build left refused goes to no other Hub`() {
        leftRefused()

        sync.changeHub()

        assertEquals(emptyList<OutboxRow>(), pending())
    }

    /** The delete is set aside for itself, and no answer comes to clear what the two leave. */
    @Test
    fun `a card refused is not told of once its delete cannot be sent`() {
        val made = maker.make(NOTE, STACK)
        val create = pending().single()
        maker.takeBack(made)
        val delete = pending().single { it.op == "delete" }
        db.outbox().decided(create.seq, TransferState.REJECTED.column, answered(create, MutationOutcome.REJECTED, RejectReason.SCHEMA), 1)

        sync.refuse(delete.mutationId)

        assertEquals(Card.Unmade(), cards().of[STACK])
    }

    @Test
    fun `cards the store does not take are none of them made, and the one refused stays told of`() {
        maker.make(NOTE, STACK)
        refuse(pending().single(), RejectReason.SCHEMA)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER third BEFORE INSERT ON mutation_outbox WHEN (SELECT COUNT(*) FROM mutation_outbox) > 1 BEGIN SELECT RAISE(ABORT, 'disk full'); END")

        assertThrows(SQLException::class.java) { maker.make(NOTE) }

        assertEquals(0, pending().size)
        assertEquals(Card.Unmade(Refusal(RejectReason.SCHEMA)), cards().of[STACK])
        assertEquals(1, wrote)
    }

    private fun leftRefused() {
        val made = maker.make(NOTE, STACK)
        val create = pending().single()
        maker.takeBack(made)
        val delete = pending().single { it.op == "delete" }
        db.outbox().decided(create.seq, TransferState.REJECTED.column, answered(create, MutationOutcome.REJECTED, RejectReason.SCHEMA), 1)
        db.outbox().decided(delete.seq, TransferState.SETTLED.column, answered(delete, MutationOutcome.APPLIED), 1)
    }

    private fun answered(row: OutboxRow, outcome: MutationOutcome, reason: RejectReason? = null) =
        wireJson.encodeToString(MutationResult.serializer(), MutationResult(row.mutationId, outcome, reason = reason))

    private fun cards(): CardMaker.Cards = runBlocking { maker.observe(NOTE).first() }

    private fun pending(): List<OutboxRow> = db.outbox().inState(TransferState.PENDING.column)

    private fun rejected(): List<OutboxRow> = db.outbox().inState(TransferState.REJECTED.column)

    private fun refuse(row: OutboxRow, reason: RejectReason?) =
        sync.onResults(listOf(MutationResult(row.mutationId, MutationOutcome.REJECTED, reason = reason)))

    private fun create(row: OutboxRow) = wireJson.decodeFromString(MutationSerializer, row.body) as CreateItem

    private fun blockOf(row: OutboxRow) = (create(row).data.fields["forked_from_block"] as JsonPrimitive).content

    /** The card the create [row] made, as the Hub sends it. */
    private fun sent(row: OutboxRow, title: String? = null): CachedRow {
        val data = create(row).data.let { if (title == null) it else it.copy(title = title) }
        val hubs = mapOf("id" to JsonPrimitive(row.entityId), "schema_version" to JsonPrimitive(1), "rev" to JsonPrimitive(9))
        return CachedRow("item", row.entityId, 9, JsonObject(wireJson.encodeToJsonElement(ItemData.serializer(), data).jsonObject + hubs).toString())
    }

    private fun card(at: Int, title: String, block: String) = CachedRow(
        "item",
        id(at),
        1,
        """{"id":"${id(at)}","kind":"flashcard","schema_version":1,"title":"$title","rev":1,
            "fields":{"forked_from_artifact":"${id(41)}","forked_from_block":"$block"}}""",
    )

    private var since = 0L

    private fun pull(vararg rows: CachedRow, epoch: String = EPOCH, more: Boolean = false) {
        val changes = rows.map { Change(EntityName(it.entity), it.id, it.rev, deleted = false, data = wireJson.parseToJsonElement(it.data).jsonObject) }
        sync.beginPull()
        sync.applyPage(ChangesPage(HUB, epoch, changes, nextSince = ++since, hasMore = more))
    }

    private companion object {
        const val HUB = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
        const val OTHER_EPOCH = "1e2d3c4b-5a69-4788-9a0b-c1d2e3f4a5b6"
        const val STACK = "stack"
        const val QUIZ = "quiz"

        /** Asks what [STACK] does. */
        const val AGAIN = "again"
        const val QUEUE = "queue"
        val BODY = "a1".repeat(32)

        /** Read as the app reads one, with a paragraph and a quiz one of whose choices is no text, which make no card. */
        val NOTE = CardMaker.Note(
            id(41),
            id(1),
            ArtifactBody.read(
                body(
                    block("p", "스택은 후입선출이다."),
                    block(STACK, "스택은?", "question"),
                    block(QUIZ, "덱은?", "quiz", page("ab".repeat(32), 7), """{"choices":["O(1)","O(n)"],"answer":0,"explanation":"양 끝이다."}"""),
                    block("bad", "트리는?", "quiz", payload = """{"choices":["하나",2,"둘"],"answer":0}"""),
                    block(AGAIN, " 스택은? [^1]", "question"),
                    block(QUEUE, "큐는?", "question"),
                ).byteInputStream(),
            ).blocks.map { it.json },
        )
    }
}
