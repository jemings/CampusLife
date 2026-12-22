package campuslife.android.ui

import android.content.Context
import android.os.Bundle
import android.os.Parcel
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.cards.Deck
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.FeedRead
import campuslife.android.data.Recalls
import campuslife.wire.Rating
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A review as it goes: each press counts once, and the card asked about is the review's own (#66 decisions 4 and 8). */
@RunWith(AndroidJUnit4::class)
class CardsModelTest {
    private lateinit var store: ModelStore
    private lateinit var rig: CardsRig
    private lateinit var model: CardsModel
    private val busy = Held()

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        rig = CardsRig(store.db)
        put(HubRows.course(10, "자료구조"), HubRows.course(11, "선형대수"))
        put(HubRows.flashcard(1, "스택은?", course = 10), HubRows.flashcard(2, "큐는?", course = 10), HubRows.flashcard(3, "기저는?", course = 11))
        model = followed(store.scope(Dispatchers.IO))
    }

    @After
    fun close() {
        busy.release()
        store.close()
    }

    @Test
    fun `a review asks each card due once, in one order, and ends with how many were rated`() {
        begin()
        assertEquals(listOf(id(1), "스택은?", false), round().let { listOf(it.card, it.front, it.revealed) })

        rate(1, Rating.GOOD)
        assertEquals(listOf(id(2), false, 1), round().let { listOf(it.card, it.revealed, it.rated) })
        model.skip(id(2))
        rate(3, Rating.AGAIN)

        assertEquals(listOf(null, 2), round().let { listOf(it.card, it.rated) })
        assertEquals(listOf(id(1) to Rating.GOOD, id(3) to Rating.AGAIN), rig.recorded().map { it.itemId to it.rating })
        assertEquals(listOf(rig.now, rig.now), rig.recorded().map { it.at })
        // The one skipped is due still, and those rated are not by the time the end is told.
        assertEquals(listOf(id(2)), deck().due.map { it.id })
    }

    @Test
    fun `a card is rated only once it was turned, and a press on a card that is gone by is none on the next`() {
        begin()
        model.rate(id(1), Rating.GOOD)
        assertEquals(id(1) to false, round().let { it.card to it.storing })
        rate(1, Rating.GOOD)

        model.rate(id(1), Rating.GOOD)
        model.reveal(id(1))
        model.skip(id(1))

        assertEquals(listOf(id(2), false, false), round().let { listOf(it.card, it.revealed, it.storing) })
        assertEquals(1, rig.recorded().size)
    }

    @Test
    fun `pressed twice before the store answers counts once`() {
        val slow = followed(store.scope(busy))
        until(slow) { it.deck.value != null }
        slow.start(null, every = false)
        slow.reveal(id(1))

        slow.rate(id(1), Rating.AGAIN)
        slow.rate(id(1), Rating.EASY)
        assertTrue(slow.state.value.round!!.storing)
        // Nothing passes the card by while its rating is on its way.
        slow.skip(id(1))
        assertEquals(id(1), slow.state.value.round!!.card)
        until(slow) { it.state.value.round?.card == id(2) }

        assertEquals(listOf(Rating.AGAIN), rig.recorded().map { it.rating })
        assertEquals(1, slow.state.value.round!!.rated)
    }

    @Test
    fun `a full disk is told and the card stays, turned, to be rated again`() {
        begin()
        model.reveal(id(1))
        store.fillDisk()
        model.rate(id(1), Rating.HARD)
        until { round().failed }
        assertEquals(listOf(id(1), true, false, 0), round().let { listOf(it.card, it.revealed, it.storing, it.rated) })
        assertEquals(0, rig.recorded().size)

        store.freeDisk()
        rate(1, Rating.HARD)

        assertEquals(id(2) to false, round().let { it.card to it.failed })
        assertEquals(listOf(Rating.HARD), rig.recorded().map { it.rating })
    }

    @Test
    fun `a card deleted or purged as it is asked about takes no rating, and the review goes on past it`() {
        begin()
        model.reveal(id(1))
        put(HubRows.flashcard(1, "스택은?", course = 10, deleted = true))
        store.db.cache().remove("item", id(2))
        model.rate(id(1), Rating.GOOD)
        until { !round().storing && deck().cards(id(1), id(2)).isEmpty() }

        assertEquals(id(1) to "스택은?", round().let { it.card to it.front })
        assertEquals(0, rig.recorded().size)
        model.skip(id(1))

        assertEquals(id(3), round().card)
        rate(3, Rating.GOOD)
        assertEquals(1, round().rated)
    }

    /** A pull that brings a card before it, a recall of it from another device, and midnight. */
    @Test
    fun `nothing that comes meanwhile puts another card under the finger`() {
        begin()
        rate(1, Rating.GOOD)
        model.reveal(id(2))
        put(HubRows.flashcard(0, "새 카드", course = 10), HubRows.recall(50, 2, "good", "2026-03-04T00:30:00.000Z"))
        until { deck().card(id(2))?.schedule != null && deck().card(id(0)) != null }
        assertEquals(id(2) to true, round().let { it.card to it.revealed })

        rig.now += Duration.ofDays(1)
        model.lookAgain()
        until { deck().today == LocalDate.of(2026, 3, 5) }
        assertEquals(id(2) to true, round().let { it.card to it.revealed })
        rate(2, Rating.GOOD)

        assertEquals(id(3), round().card)
        assertEquals(LocalDate.of(2026, 3, 11), deckWhere { it.card(id(2))?.recalls?.size == 2 }.card(id(2))?.schedule?.nextOn)
    }

    @Test
    fun `the cards due turn with the day in Seoul`() {
        put(HubRows.recall(50, 1, "good", "2026-03-04T00:30:00.000Z"))
        deckWhere { deck -> deck.due.map { it.id } == listOf(id(2), id(3)) }

        // 23:59:59 and then midnight in Seoul.
        rig.now = Instant.parse("2026-03-04T14:59:59Z")
        model.lookAgain()
        assertEquals(LocalDate.of(2026, 3, 4), deck().today)
        rig.now = Instant.parse("2026-03-04T15:00:00Z")
        model.lookAgain()

        assertEquals(listOf(id(1), id(2), id(3)), deckWhere { it.today == LocalDate.of(2026, 3, 5) }.due.map { it.id })
    }

    @Test
    fun `before an exam every card of the course is asked, a pass before its day moves nothing and Again does`() {
        put(HubRows.recall(50, 1, "good", "2026-03-04T00:30:00.000Z"), HubRows.recall(51, 2, "good", "2026-03-04T00:30:00.000Z"))
        deckWhere { it.due.size == 1 }
        model.start(id(10), every = false)
        assertNull("none of the course is due", model.state.value.round)

        model.start(id(10), every = true)
        rate(1, Rating.EASY)
        rate(2, Rating.AGAIN)

        assertNull(round().card)
        val after = deckWhere { it.card(id(2))?.lapses == 1L && it.card(id(1))?.recalls?.size == 2 }
        assertEquals(LocalDate.of(2026, 3, 5), after.card(id(1))?.schedule?.nextOn)
        assertEquals(1L to 0L, after.card(id(1))!!.schedule!!.let { it.reps to it.lapses })
        assertEquals(0L to 1L, after.card(id(2))!!.schedule!!.let { it.reps to it.lapses })
    }

    @Test
    fun `a course chosen lists and reviews its own`() {
        model.choose(id(11))
        assertEquals(listOf(id(3)), deckWhere { it.course == id(11) }.due.map { it.id })

        model.start(id(11), every = false)
        rate(3, Rating.GOOD)

        assertNull(round().card)
    }

    @Test
    fun `a review set aside goes on where it was, and one at its end is over`() {
        begin()
        rate(1, Rating.GOOD)
        model.reveal(id(2))
        val before = round()

        model.close()
        assertEquals(before to false, model.state.value.let { it.round to it.open })
        model.resume()
        assertEquals(before to true, model.state.value.let { it.round to it.open })
        model.skip(id(2))
        model.skip(id(3))
        model.close()

        assertEquals(CardsModel.State(), model.state.value)
    }

    @Test
    fun `what a process leaves behind comes back as it was, by its bytes`() {
        model.choose(id(10))
        deckWhere { it.course == id(10) }
        model.start(id(10), every = true)
        rate(1, Rating.GOOD)
        model.reveal(id(2))

        val again = cardsOf(kept(model.state.value.toBundle()))

        assertEquals(model.state.value, again)
        assertEquals(CardsModel.State(), cardsOf(kept(CardsModel.State().toBundle())))
    }

    /** The process ended after the store took the rating and before the review went on. */
    @Test
    fun `a card whose rating was stored as the process ended is not asked again`() {
        begin()
        model.reveal(id(1))
        val saved = model.state.value
        Recalls(store.db, campuslife.android.data.UserData(store.db)).record(saved.round!!.id, id(1), Rating.AGAIN, rig.now)

        val next = rig.model(store.scope(Dispatchers.IO))
        next.restore(cardsOf(kept(saved.toBundle())))
        assertEquals(id(1), next.state.value.round?.card)
        store.scope().launch { next.deck.collect {} }

        until(next) { it.state.value.round?.card == id(2) }
        assertEquals(1 to false, next.state.value.round!!.let { it.rated to it.revealed })
        assertEquals(1, rig.recorded().size)
    }

    /** The phone's clock was ahead, and a pass brought the Hub's refusal before the app was opened again (D41). */
    @Test
    fun `a card whose rating the Hub refused after the process ended takes another, and only then does the review go on`() {
        begin()
        model.reveal(id(1))
        val saved = model.state.value
        Recalls(store.db, campuslife.android.data.UserData(store.db)).record(saved.round!!.id, id(1), Rating.AGAIN, rig.now + Duration.ofDays(2))
        store.db.outbox().inState("pending").single().let { store.db.outbox().move(it.seq, "rejected") }

        model = followed(store.scope(Dispatchers.IO), saved = cardsOf(kept(saved.toBundle())))
        rate(1, Rating.GOOD)

        assertEquals(listOf(id(1) to Rating.GOOD), rig.recorded().map { it.itemId to it.rating })
        assertEquals(listOf(id(2), 1), round().let { listOf(it.card, it.rated) })
    }

    /** D24: the cache is emptied under a review; the card asked about is neither gone nor passed over. */
    @Test
    fun `while the cards are read again a review waits, and goes on once they are here`() {
        begin()
        rate(1, Rating.GOOD)
        rig.feed.value = FeedRead.AGAIN
        store.db.cache().clear()
        val waiting = deckWhere { it.again && it.card(id(2)) == null }
        assertEquals(0, waiting.dueInAll)
        assertEquals(id(2), round().card)
        model.start(null, every = false)
        assertEquals("none begins meanwhile", 1, round().rated)

        put(HubRows.flashcard(1, "스택은?"), HubRows.flashcard(2, "큐는?"))
        rig.feed.value = FeedRead.WHOLE
        deckWhere { !it.again && it.card(id(2)) != null }

        rate(2, Rating.GOOD)
        assertEquals(listOf(null, 2), round().let { listOf(it.card, it.rated) })
        assertEquals("what was rated before counts still", LocalDate.of(2026, 3, 5), deck().card(id(1))?.schedule?.nextOn)
    }

    @Test
    fun `each review is its own, so a card is rated once in each`() {
        begin()
        val first = round().id
        rate(1, Rating.AGAIN)
        model.start(id(10), every = true)

        assertNotEquals(first, round().id)
        rate(1, Rating.AGAIN)

        assertEquals(2L, deckWhere { it.card(id(1))?.recalls?.size == 2 }.card(id(1))?.lapses)
    }

    @Test
    fun `a phone more than a day ahead of the Hub is told of, until its clock is set right`() {
        assertFalse(model.phoneAhead.value)
        rig.hubClock.hear(rig.now - Duration.ofDays(2))
        until { model.phoneAhead.value }

        rig.now -= Duration.ofDays(2)
        model.lookAgain()

        until { !model.phoneAhead.value }
    }

    private fun begin() = model.start(null, every = false)

    /** Turns the card numbered [at] and rates it, and waits for the store. */
    private fun rate(at: Int, rating: Rating) {
        assertEquals(id(at), round().card)
        model.reveal(id(at))
        model.rate(id(at), rating)
        until { round().card != id(at) }
    }

    private fun round(): CardsModel.Round = model.state.value.round!!

    private fun deck(): Deck = model.deck.value!!

    private fun Deck.cards(vararg ids: String) = ids.mapNotNull(::card)

    private fun deckWhere(holds: (Deck) -> Boolean): Deck = runBlocking { withTimeout(TIMEOUT) { model.deck.first { it != null && holds(it) }!! } }

    private fun until(of: CardsModel = model, holds: (CardsModel) -> Boolean) {
        val end = System.nanoTime() + Duration.ofMillis(TIMEOUT).toNanos()
        while (true) {
            busy.runAll()
            if (holds(of)) return
            assertTrue("nothing came of it: ${of.state.value}", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    /** A model as a screen follows it, its cards read. */
    private fun followed(scope: kotlinx.coroutines.CoroutineScope, saved: CardsModel.State = CardsModel.State()): CardsModel = rig.model(scope).also { made ->
        made.restore(saved)
        store.scope().launch { made.deck.collect {} }
        until(made) { it.deck.value != null }
    }

    private fun put(vararg rows: campuslife.android.data.CachedRow) = rows.forEach(store.db.cache()::put)

    /** As the system keeps it, by its bytes. */
    private fun kept(saved: Bundle): Bundle {
        val parcel = Parcel.obtain()
        saved.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        return Bundle.CREATOR.createFromParcel(parcel)
    }

    private companion object {
        const val TIMEOUT = 10_000L

        fun id(at: Int) = HubRows.id(at)
    }
}
