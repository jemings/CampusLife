package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CardMaker
import campuslife.android.data.CardMaker.Card
import campuslife.android.data.UserData
import campuslife.android.lectures.NoteVersion
import campuslife.android.ui.CardMaking.Told
import campuslife.android.ui.LecturesRig.Companion.block
import campuslife.android.ui.LecturesRig.Companion.body
import campuslife.wire.CreateItem
import campuslife.wire.MutationSerializer
import campuslife.wire.wireJson
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The making of cards on "강의": one write at a time, "되돌리기" right after, and what the store failed (#236 decision 6). */
@RunWith(AndroidJUnit4::class)
class CardMakingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val busy = Held()
    private lateinit var store: ModelStore
    private lateinit var rig: LecturesRig
    private lateinit var model: LecturesModel
    private val making get() = model.making

    @Before
    fun open() {
        store = ModelStore(
            Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
                .allowMainThreadQueries().build(),
        )
        rig = LecturesRig(store.db, folder.root)
        rig.here(NOTE, body(block("a", "스택은?", "question"), block("b", "큐는?", "question")))
        for (row in listOf(HubRows.lecture(1, "3주차"), HubRows.lecture(2, "4주차"), HubRows.note(41, 1, NOTE))) store.db.cache().put(row)
        model = rig.model(store.scope(Dispatchers.Default))
        val screen = store.scope(Dispatchers.Default)
        for (flow in listOf(model.list, model.detail, making.shown)) screen.shows(flow)
        openLecture(1)
        eventually(making.shown) { it != null }
    }

    @After
    fun close() {
        busy.release()
        store.close()
    }

    @Test
    fun `two presses, on one question or two, store one card at a time`() {
        val held = heldMaking()

        held.make("a")
        assertEquals(true, held.state.value.writing)
        held.make("a")
        held.make("b")
        busy.runAll()

        assertEquals(listOf("a"), creates())
        assertEquals(false, held.state.value.writing)
        held.make("b")
        busy.runAll()
        assertEquals(listOf("a", "b"), creates())
    }

    @Test
    fun `cards just made are taken back, all of the last press alone`() {
        make("a")
        val one = making.state.value.undo
        make(null)
        assertEquals(1, eventually(making.state) { it.undo !== one }.undo?.made?.size)

        making.undo()

        eventually(making.state) { !it.writing && it.undo == null }
        eventually(making.shown) { it!!.cards.of == mapOf("a" to Card.Made(unsent = true), "b" to Card.Unmade()) }
        assertNull(making.state.value.told)
        making.undo()
        assertEquals(1, ops().count { it == "delete" })
    }

    @Test
    fun `a press that finds the card made leaves what can be taken back`() {
        make("a")
        val undo = making.state.value.undo

        making.make("a")

        eventually(making.state) { !it.writing }
        assertEquals(undo, making.state.value.undo)
    }

    @Test
    fun `what was made is taken back only for a while on the clock, though the timer has not run`() {
        make("a")
        rig.now = rig.now.plus(CardMaking.UNDO_FOR)

        making.undo()

        eventually(making.state) { !it.writing && it.undo == null }
        assertEquals(listOf("create"), ops())
    }

    @Test
    fun `되돌리기 goes by itself after a while, and the timer of one press leaves the next one's`() {
        val time = TestCoroutineScheduler()
        val clock = TestClock { Instant.parse("2026-03-04T01:00:00Z").plusMillis(time.currentTime) }
        val timed = CardMaking(
            CardMaker(store.db, UserData(store.db), rig.feed),
            flowOf(making.shown.value!!.note),
            clock,
            store.scope(UnconfinedTestDispatcher(time)),
        )
        fun pass(ms: Long) {
            time.advanceTimeBy(ms)
            time.runCurrent()
        }
        store.scope(Dispatchers.Default).shows(timed.shown)
        eventually(timed.shown) { it != null }

        timed.make("a")
        pass(9_000)
        timed.make("b")
        val second = timed.state.value.undo
        pass(CardMaking.UNDO_FOR.toMillis() - 9_000 + 1)
        assertNotNull(second)
        assertSame(second, timed.state.value.undo)

        pass(9_000)
        assertNull(timed.state.value.undo)
    }

    @Test
    fun `leaving the lecture ends the taking back, of a card still being stored too`() {
        make("a")
        model.leave()
        assertNull(making.state.value.undo)

        openLecture(1)
        eventually(making.shown) { it != null }
        val held = heldMaking()
        held.make("b")
        held.forgetUndo()
        busy.runAll()

        assertEquals(listOf("a", "b"), creates())
        assertNull(held.state.value.undo)
    }

    @Test
    fun `cards the store does not take are told of, nothing is there to take back, and the next press stores them`() {
        store.fillDisk()
        making.make()
        eventually(making.state) { it.told == Told.NotStored }
        assertNull(making.state.value.undo)
        assertEquals(false, making.state.value.writing)
        assertEquals(2, making.shown.value?.cards?.left)

        store.freeDisk()
        make(null)

        assertNull(making.state.value.told)
        assertEquals(2, creates().size)
    }

    @Test
    fun `the cards of a version of the note are none of another version's`() {
        val shown = making.shown.value!!
        fun version(at: Int) = NoteVersion(id(at), NOTE, Instant.parse("2026-03-04T01:00:00Z"))

        assertSame(shown.cards, shown.of(version(41)))
        assertNull(shown.of(version(42)))
        assertNull(shown.of(null))
    }

    @Test
    fun `a taking back the store does not take is told of, and the card stays`() {
        make("a")
        store.fillDisk()

        making.undo()

        eventually(making.state) { it.told == Told.NotTakenBack && !it.writing }
        assertEquals(Told.NotTakenBack, making.state.value.toldOn(id(1)))
        assertNull(making.state.value.toldOn(id(2)))
        assertEquals(listOf("create"), ops())
        making.dismissTold()
        assertNull(making.state.value.told)
    }

    @Test
    fun `a card recalled on another device since stays, and that is told`() {
        make("a")
        val card = store.db.outbox().inState("pending").single().entityId
        store.db.cache().put(CachedRow("recall", id(70), 1, """{"id":"${id(70)}","item_id":"$card","rating":"good","at":"2026-03-04T01:00:00.000Z"}"""))

        making.undo()

        eventually(making.state) { it.told == Told.Kept(1) }
        assertEquals(listOf("create"), ops())
    }

    /** The cards of the note open, whose writes wait until [busy] runs them. */
    private fun heldMaking(): CardMaking {
        val note = making.shown.value!!.note
        val making = CardMaking(
            CardMaker(store.db, UserData(store.db), rig.feed),
            flowOf(note),
            TestClock { rig.now },
            store.scope(busy),
        )
        store.scope(Dispatchers.Default).shows(making.shown)
        val end = System.nanoTime() + TIMEOUT * 1_000_000
        while (making.shown.value == null && System.nanoTime() < end) {
            busy.runAll()
            Thread.sleep(10)
        }
        return making
    }

    private fun make(block: String?) {
        val before = making.state.value.undo
        making.make(block)
        eventually(making.state) { !it.writing && it.undo != null && it.undo !== before }
    }

    private fun openLecture(at: Int) {
        val list = eventually(model.list) { it?.courses?.isNotEmpty() == true }!!
        model.open(list.courses.flatMap { it.lectures }.single { it.id == id(at) })
    }

    private fun ops(): List<String> = store.db.outbox().inState("pending").map { it.op }

    /** The blocks cards were made of. */
    private fun creates(): List<String> = store.db.outbox().inState("pending")
        .mapNotNull { wireJson.decodeFromString(MutationSerializer, it.body) as? CreateItem }
        .map { it.data.fields.getValue("forked_from_block").toString().trim('"') }

    private fun CoroutineScope.shows(flow: Flow<*>) = launch(start = CoroutineStart.UNDISPATCHED) { flow.collect {} }

    private fun <T> eventually(flow: Flow<T>, holds: (T) -> Boolean): T = runBlocking { withTimeout(TIMEOUT) { flow.first(holds) } }

    private companion object {
        const val TIMEOUT = 10_000L
        val NOTE = "a1".repeat(32)
    }
}
