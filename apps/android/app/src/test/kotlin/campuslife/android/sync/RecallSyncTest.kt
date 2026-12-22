package campuslife.android.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.HubCopies
import campuslife.android.data.Recalls
import campuslife.android.data.SyncStore
import campuslife.android.data.SyncStoreTest.MovingClock
import campuslife.android.data.UserData
import campuslife.wire.Rating
import campuslife.wire.RejectReason
import campuslife.wire.wireJson
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Reviews made with no Hub near, and what becomes of them once there is one (#66 decisions 2 and 6, D24). */
@RunWith(AndroidJUnit4::class)
class RecallSyncTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clock = MovingClock(Instant.parse("2026-03-04T01:00:00Z"))
    private val hub = FakeHub()
    private lateinit var db: CampusLifeDatabase
    private lateinit var store: SyncStore
    private lateinit var recalls: Recalls

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        store = SyncStore(db, BlobFiles(folder.newFolder()), clock, HubCopies(folder.newFolder(), clock))
        recalls = Recalls(db, UserData(db), store.feed)
        hub.write("item", CARD, wireJson.parseToJsonElement(HubRows.flashcard(1, "스택은?").data).jsonObject)
        hub.write("item", OTHER, wireJson.parseToJsonElement(HubRows.flashcard(2, "큐는?").data).jsonObject)
        assertEquals(SyncOutcome.Synced(), engine().run(false))
    }

    @After
    fun close() = db.close()

    @Test
    fun `reviews of days without a Hub count as they are made, and go to it with the times they were made at`() {
        for (day in 0L..2L) {
            hub.once({ true }) { throw IOException("no Hub") }
            assertEquals(SyncOutcome.HubNotReached, engine().run(false))
            recalls.record("0000000$day-0000-4000-8000-000000000001", CARD, Rating.GOOD, clock.now)
            clock.now += Duration.ofDays(if (day == 0L) 1 else 6)
        }
        // First passes on 3/4 and 3/5, and the one six days later: 6 days × 2.5.
        val offline = schedule()
        assertEquals(LocalDate.of(2026, 3, 26), offline?.nextOn)

        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(listOf("2026-03-04T01:00:00.000Z", "2026-03-05T01:00:00.000Z", "2026-03-11T01:00:00.000Z"), sentAt())
        assertEquals(offline, schedule())
    }

    @Test
    fun `an answer lost on the way makes no second recall`() {
        recalls.record(ROUND, CARD, Rating.AGAIN, clock.now)
        hub.loseAnswer { it.path == "/v1/mutations" }
        assertEquals(SyncOutcome.HubNotReached, engine().run(false))

        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(1, sentAt().size)
        assertEquals(1L, schedule()?.lapses)
    }

    @Test
    fun `a Hub restored to before a review gets it again`() {
        val backup = hub.backup()
        recalls.record(ROUND, CARD, Rating.GOOD, clock.now)
        assertEquals(SyncOutcome.Synced(), engine().run(false))
        val before = schedule()
        assertEquals(1, sentAt().size)

        hub.restore(backup, EPOCH_2)
        assertEquals(0, sentAt().size)
        assertEquals(SyncOutcome.Synced(), engine().run(false))

        assertEquals(1, sentAt().size)
        assertEquals(before, schedule())
    }

    /** As the Hub answers a phone a day ahead for one, and for the other that its card was purged meanwhile. */
    @Test
    fun `a review the Hub refuses is told apart by why, and the others count`() {
        val third = Recalls.recallId(OTHER_ROUND, OTHER)
        recalls.record(ROUND, CARD, Rating.GOOD, clock.now)
        recalls.record(ROUND, OTHER, Rating.GOOD, clock.now)
        recalls.record(OTHER_ROUND, OTHER, Rating.AGAIN, clock.now)
        hub.once({ it.path == "/v1/mutations" }) { request ->
            val ids = hub.requests.last().json().getValue("mutations").jsonArray.map { it.jsonObject.getValue("mutation_id").jsonPrimitive.content }
            val refused = listOf("schema", "link_target_missing").zip(ids) { why, id -> """{"mutation_id":"$id","result":"rejected","reason":"$why"}""" }
            hub.response(request, 200, """{"results":[${(refused + """{"mutation_id":"${ids[2]}","result":"applied"}""").joinToString(",")}]}""")
        }

        assertEquals(SyncOutcome.Synced(), engine().run(false))

        val cards = runBlocking { recalls.observe().first() }
        assertEquals(setOf(RejectReason.SCHEMA to 1, RejectReason.LINK_TARGET_MISSING to 1), cards.refused.map { it.reason to it.seqs.size }.toSet())
        assertEquals(listOf(emptyList(), listOf(third)), cards.cards.map { card -> card.recalls.map { it.id } })
    }

    private fun engine(): SyncEngine {
        val client = HubClient("http://hub.test/".toHttpUrl(), FakeHub.HUB_ID, FakeHub.TOKEN, OkHttpClient.Builder().addInterceptor(hub).build())
        return SyncEngine(store, client, clock, "0.1.0")
    }

    private fun schedule() = runBlocking { recalls.observe().first() }.cards.first { it.id == CARD }.schedule

    /** The times of the recalls the Hub has. */
    private fun sentAt(): List<String> = hub.held("recall").map { it.getValue("at").jsonPrimitive.content }.sorted()

    private companion object {
        val CARD = HubRows.id(1)
        val OTHER = HubRows.id(2)
        const val ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a61"
        const val OTHER_ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a62"
        const val EPOCH_2 = "1e2d3c4b-5a69-4788-9a0b-c1d2e3f4a5b6"
    }
}
