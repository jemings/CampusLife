package campuslife.android.data

import android.database.SQLException
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.ui.LecturesRig.Companion.block
import campuslife.android.ui.LecturesRig.Companion.body
import campuslife.android.ui.LecturesRig.Companion.page
import campuslife.wire.ArtifactBody
import campuslife.wire.CreateItem
import campuslife.wire.Delete
import campuslife.wire.MutableEntity
import campuslife.wire.Mutation
import campuslife.wire.wireJson
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The cards this phone makes of a note's questions, and how it knows which are made (#236 decisions 1-7). */
@RunWith(AndroidJUnit4::class)
class CardMakerTest {
    private val db = memoryDatabase()
    private val items = UserData(db)
    private val maker = CardMaker(db)

    @Before
    fun open() = store(HubRows.course(5, "자료구조"), HubRows.lecture(1, "3주차", course = 5), HubRows.note(41, 1, BODY))

    @After
    fun close() = db.close()

    @Test
    fun `a card made is one create of the question, its block, its note and the course now, and is made at once`() {
        store(HubRows.course(6, "알고리즘"), HubRows.lecture(1, "3주차", course = 6))

        assertEquals(1, maker.make(NOTE, QUIZ).size)

        val data = creates().single().data
        assertEquals("덱은?", data.title)
        assertEquals("양 끝이다.", data.body)
        val fields = """{"forked_from_artifact":"${id(41)}","forked_from_block":"$QUIZ","course_id":"${id(6)}",
            "refs":[{"key":"1","locators":[${page("ab".repeat(32), 7)}]}],"mcq":{"choices":["O(1)","O(n)"],"answer":0}}"""
        assertEquals(wireJson.parseToJsonElement(fields), wireJson.parseToJsonElement(data.fields.toString()))
        assertEquals(true, cards().of[QUIZ])
        assertEquals(false, cards().of[STACK])
    }

    @Test
    fun `a block that makes no card has none to tell of`() {
        assertEquals(setOf(STACK, QUIZ, AGAIN, QUEUE), cards().of.keys)
        assertEquals(emptyList<CardMaker.Made>(), maker.make(NOTE, "p"))
        assertEquals(emptyList<CardMaker.Made>(), maker.make(NOTE, "bad"))
        assertEquals(emptyList<Mutation>(), db.applied())
    }

    @Test
    fun `two presses at one moment, on two threads, make one card`() {
        val threads = Executors.newFixedThreadPool(2)
        try {
            val both = threads.invokeAll(List(2) { Callable { maker.make(NOTE, STACK) } }).map { it.get().size }

            assertEquals(listOf(0, 1), both.sorted())
            assertEquals(1, db.applied().size)
        } finally {
            threads.shutdown()
        }
    }

    @Test
    fun `a question asked twice in the note is one card, whichever is pressed, and all that are left make one of each`() {
        assertEquals(3, cards().left)
        maker.make(NOTE, AGAIN)
        assertEquals(listOf(true, true), listOf(STACK, AGAIN).map(cards().of::get))
        assertEquals(2, cards().left)
        assertEquals(0, maker.make(NOTE, STACK).size)

        assertEquals(2, maker.make(NOTE).size)

        assertEquals(listOf(AGAIN, QUIZ, QUEUE), creates().map(::blockOf))
        assertEquals(0, cards().left)
        assertEquals(0, maker.make(NOTE).size)
    }

    @Test
    fun `a card edited since is made, and one in the trash can be made again`() {
        val edited = card(60, "고친 질문", STACK)
        store(edited)
        assertEquals(true, cards().of[STACK])
        assertEquals(0, maker.make(NOTE, AGAIN).size)

        store(edited.copy(rev = 2, data = edited.data.dropLast(1) + ""","deleted_at":"2026-03-04T00:00:00.000Z"}"""))

        assertEquals(false, cards().of[STACK])
        assertEquals(1, maker.make(NOTE, STACK).size)
    }

    @Test
    fun `a card made stays made after the process ends`() {
        maker.make(NOTE, STACK)

        assertEquals(true, runBlocking { CardMaker(db).observe(NOTE).first() }.of[STACK])
    }

    @Test
    fun `nothing is made of a note that is not the current one`() {
        store(HubRows.note(42, 1, "c2".repeat(32), "2026-03-03T05:00:00.000Z"))

        assertEquals(0, maker.make(NOTE).size)
        assertEquals(emptyList<Mutation>(), db.applied())
    }

    @Test
    fun `nothing is made for a session in the trash, or gone`() {
        store(HubRows.lecture(1, "3주차", course = 5, deleted = true))
        assertEquals(0, maker.make(NOTE).size)
        db.cache().remove("item", id(1))
        assertEquals(0, maker.make(NOTE).size)
        assertEquals(emptyList<Mutation>(), db.applied())
    }

    @Test
    fun `cards taken back go to the trash, all of one press, and can be made again`() {
        val made = maker.make(NOTE)

        assertEquals(0, maker.takeBack(made))

        assertEquals(made.map { it.id }, creates().map { it.id })
        assertEquals(made.map { it.id }, deletes())
        assertEquals(3, cards().left)
        assertEquals(1, maker.make(NOTE, STACK).size)
    }

    @Test
    fun `a card edited or recalled since is not taken back`() {
        val made = maker.make(NOTE)
        val (edited, recalled, neither) = made.map { it.id }
        items.patch(EntityRef(MutableEntity.ITEM, edited), UserData.Drawn(mapOf("title" to JsonPrimitive("스택은?")), items.item(edited)!!.mark)) { mapOf("title" to JsonPrimitive("고친 질문")) }
        db.cache().put(CachedRow("recall", id(70), 1, """{"id":"${id(70)}","item_id":"$recalled","rating":"good","at":"2026-03-04T01:00:00.000Z"}"""))

        assertEquals(2, maker.takeBack(made))

        assertEquals(listOf(neither), deletes())
        assertEquals(1, cards().left)
    }

    @Test
    fun `a card put in the trash since is taken back already, and none is said to stay`() {
        val made = maker.make(NOTE, STACK)
        items.delete(EntityRef(MutableEntity.ITEM, made.single().id))

        assertEquals(0, maker.takeBack(made))

        assertEquals(1, deletes().size)
    }

    @Test
    fun `cards the store does not take are none of them made`() {
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER third BEFORE INSERT ON mutation_outbox WHEN (SELECT COUNT(*) FROM mutation_outbox) > 1 BEGIN SELECT RAISE(ABORT, 'disk full'); END")

        assertThrows(SQLException::class.java) { maker.make(NOTE) }

        assertEquals(emptyList<Mutation>(), db.applied())
        assertEquals(3, cards().left)
    }

    private fun cards(): CardMaker.Cards = runBlocking { maker.observe(NOTE).first() }

    private fun creates(): List<CreateItem> = db.applied().filterIsInstance<CreateItem>()

    private fun deletes(): List<String> = db.applied().filterIsInstance<Delete>().map { it.id }

    private fun blockOf(create: CreateItem) = (create.data.fields["forked_from_block"] as JsonPrimitive).content

    private fun card(at: Int, title: String, block: String) = CachedRow(
        "item",
        id(at),
        1,
        """{"id":"${id(at)}","kind":"flashcard","schema_version":1,"title":"$title","rev":1,
            "fields":{"forked_from_artifact":"${id(41)}","forked_from_block":"$block"}}""",
    )

    private fun store(vararg rows: CachedRow) = db.runInTransaction { rows.forEach(db.cache()::put) }

    private companion object {
        val STACK = "11".repeat(32)
        val QUIZ = "22".repeat(32)

        /** Asks what [STACK] does. */
        val AGAIN = "33".repeat(32)
        val QUEUE = "44".repeat(32)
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
