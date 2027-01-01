package campuslife.android.data

import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.cards.Deck
import campuslife.android.data.Recalls.Recorded
import campuslife.android.ui.CardsModel
import campuslife.android.ui.ItemCreator
import campuslife.android.ui.ModelStore
import campuslife.android.ui.TestClock
import campuslife.wire.Rating
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What "카드 복습" costs to open over 2,000 cards and 40,000 recalls (#66). 로컬 합성: synthetic rows in memory on the
 * machine that runs the test, so the times say how the work grows and not what a phone takes; the bounds are only wide
 * enough to catch work that grows with cards times recalls.
 */
@RunWith(AndroidJUnit4::class)
class RecallsCostTest {
    @Test
    fun `opening the cards and rating one is no work of the main thread and of no more than seconds`() {
        // Room refuses the main thread here, as in the app.
        val store = ModelStore(Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java).build())
        store.use {
            val db = store.db
            runBlocking(Dispatchers.IO) {
                db.runInTransaction(Callable { seed(db) })
            }
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            val clock = TestClock { NOW }
            val recalls = Recalls(db)
            val model = CardsModel(recalls, clock, store.scope(Dispatchers.Default), ItemCreator(UserData(db)::createAll, store.scope()))
            val screen: CoroutineScope = store.scope(Dispatchers.Default)

            val from = System.nanoTime()
            screen.launch { model.deck.collect {} }
            val deck = deckWhere(model) { true }
            val opened = Duration.ofNanos(System.nanoTime() - from)
            assertEquals(CARDS, deck.size)
            val card = deck.card(HubRows.id(0))!!
            assertEquals(CARDS * EACH, (0 until CARDS).sumOf { deck.card(HubRows.id(it))!!.recalls.size })

            val then = System.nanoTime()
            assertEquals(Recorded.STORED, runBlocking(Dispatchers.IO) { recalls.record(ROUND, card.id, Rating.GOOD, NOW) })
            deckWhere(model) { it.card(card.id)?.recalls?.size == EACH + 1 }
            val rated = Duration.ofNanos(System.nanoTime() - then)

            println("로컬 합성: 카드 ${CARDS}장, 기록 ${CARDS * EACH}개 — 열기 ${opened.toMillis()} ms, 답 하나가 화면에 보이기까지 ${rated.toMillis()} ms")
            assertTrue("$opened", opened < BOUND)
            assertTrue("$rated", rated < BOUND)
        }
    }

    private fun seed(db: CampusLifeDatabase) {
        for (at in 0 until CARDS) {
            db.cache().put(HubRows.flashcard(at, "카드 $at"))
            for (nth in 0 until EACH) {
                val day = Instant.parse("2026-01-01T01:00:00Z") + Duration.ofDays(nth * 3L)
                db.cache().put(HubRows.recall(CARDS + at * EACH + nth, at, if (nth % 7 == 3) "again" else "good", day.toString().replace("Z", ".000Z")))
            }
        }
    }

    private fun deckWhere(model: CardsModel, holds: (Deck) -> Boolean): Deck =
        runBlocking { withTimeout(120_000) { model.deck.first { it != null && holds(it) }!! } }

    private companion object {
        const val CARDS = 2_000
        const val EACH = 20
        const val ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a61"
        val NOW: Instant = Instant.parse("2026-03-04T01:00:00Z")
        val BOUND: Duration = Duration.ofSeconds(30)
    }
}
