package campuslife.android.data

import android.content.Context
import android.database.SQLException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.EntityName
import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.RejectReason
import campuslife.wire.Seen
import campuslife.wire.wireJson
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * Edits, a check and its 되돌리기 of one value, in random orders with what draws, stores, sends, answers and reads it,
 * against a plain account of the same (#239): a list of what was chosen and how each ended, which knows nothing of the
 * Outbox, of a drawing or of what waits for the store. The Hub here is the per-key compare-and-set of D18.
 */
@RunWith(AndroidJUnit4::class)
class WriteOrdersTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clock = Clock.fixed(Instant.parse("2026-03-04T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var db: CampusLifeDatabase
    private lateinit var sync: SyncStore
    private lateinit var items: UserData

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
            .allowMainThreadQueries().build()
        sync = SyncStore(db, BlobFiles(folder.newFolder()), clock, HubCopies(folder.newFolder(), clock))
        items = UserData(db)
    }

    @After
    fun close() = db.close()

    /**
     * With this device alone writing, each write goes over the last choice that stands, whatever the screen drew and whichever
     * answers came, and an 되돌리기 puts back the one before its check. The account ends at a write that waited in the Outbox
     * behind one the Hub refused: it went over what was never there (D39).
     */
    @Test
    fun `alone, each write goes over the last choice that stands`() {
        val steps = listOf("edit", "edit", "check", "undo", "run", "run", "run", "draw", "refuse", "refuse", "sync", "pull", "disk")
        repeat(ORDERS) { seed -> Order(seed, steps).play(exact = true) }
    }

    /** Another device's value is overwritten only by one who saw it, and what was chosen last is there, or in a conflict. */
    @Test
    fun `beside another device, no value unseen is written over and the last choice is not lost`() {
        val steps = listOf("edit", "back", "check", "undo", "run", "run", "draw", "sync", "pull", "other")
        repeat(ORDERS) { seed -> Order(seed, steps).play(exact = false) }
    }

    /** The Hub restored from before any of it (D24): every Mutation goes out again, and none meets another of this device. */
    @Test
    fun `across a changed epoch the last choice comes back, with no conflict`() {
        val steps = listOf("edit", "edit", "run", "run", "draw", "sync", "pull", "epoch")
        repeat(ORDERS) { seed -> assertEquals("order $seed", 0, Order(seed, steps).also { it.play(exact = false) }.conflicts) }
    }

    private enum class End { WAITS, TAKEN, REFUSED, LOST }

    private class Choice(val from: String, val to: String, val saw: Set<String>, drawing: Int) {
        var end = End.WAITS

        /** The drawing on the screen as it was stored, and then as the Hub kept another value. */
        var at = drawing
        val stands get() = end == End.WAITS || end == End.TAKEN
    }

    /** One random order, on an empty store. */
    private inner class Order(private val seed: Int, private val steps: List<String>) {
        private val random = Random(seed)
        private val log = ArrayList<String>()

        var conflicts = 0
            private set

        private var hub = FIRST
        private var rev = 0L
        private var epoch = 0

        /** The plain account: what was chosen and stored, by the Mutation that carries it, in order. */
        private val chosen = LinkedHashMap<String, Choice>()
        private val saw = HashSet<String>()

        /** What was chosen and got to the Hub, since it last kept another value, and what it kept another over, since the last choice. */
        private val everThere = HashSet<String>()
        private val recorded = HashSet<String>()

        /** Whether the Hub kept a value that was not read since. */
        private var unread = false
        private var last: String? = null
        private var drawing = 0

        private val presses = ArrayDeque<() -> Unit>()
        private var checked: Array<UserData.Wrote?>? = null
        private var full = false

        /** A write behind a refused one was answered: the account ends there. */
        private var ended = false

        private lateinit var drawn: UserData.ItemView

        private fun there(before: Choice? = null): String {
            val until = if (before == null) chosen.values.toList() else chosen.values.takeWhile { it !== before }
            return until.lastOrNull { it.stands }?.to ?: FIRST
        }

        fun play(exact: Boolean) {
            db.clearAllTables()
            db.syncMeta().put(SyncMeta(hubId = HUB, epoch = epochId(), cursor = 0))
            pull()
            draw()
            repeat(random.nextInt(10, 40)) {
                if (!ended) step(steps.random(random), exact)
            }
            disk(false)
            while (presses.isNotEmpty() && !ended) presses.removeFirst()()
            if (ended) return
            send(refuse = false, exact)
            pull()
            if (exact) {
                if (!ended) assertEquals(told(), there(), hub)
            } else {
                val last = last ?: return
                assertTrue(told("$last is lost"), hub == last || last in everThere || last in recorded)
            }
        }

        private fun step(name: String, exact: Boolean) {
            log += name
            when (name) {
                "edit" -> press("c${log.size}", exact)
                "back" -> press(FIRST, exact)
                "check" -> if (shown() != DONE) press(DONE, exact, check = true)
                "undo" -> undo(exact)
                "run" -> if (presses.isNotEmpty()) presses.removeFirst()()
                "draw" -> draw()
                "sync" -> send(refuse = false, exact)
                "refuse" -> send(refuse = true, exact)
                "pull" -> pull()
                "disk" -> disk(!full)
                "other" -> hub = "o${log.size}"
                "epoch" -> restore()
            }
        }

        private fun press(to: String, exact: Boolean, check: Boolean = false) {
            val on = UserData.Drawn(mapOf(KEY to JsonPrimitive(shown())), drawn.mark)
            val seen = saw.toSet()
            val showed = shown()
            val pressed = drawing
            val made = arrayOfNulls<UserData.Wrote>(1)
            checked = made.takeIf { check }
            presses += {
                val from = there()
                // What the screen showed already is a choice once something was chosen since, or the Hub kept another value.
                if (showed != to || unread || chosen.values.any { it.at >= pressed }) {
                    last = to
                    recorded.clear()
                }
                store(from.takeIf { it != to }, to, seen, exact) { made[0] = items.patch(REF, on) { mapOf(KEY to JsonPrimitive(to)) } }
            }
        }

        private fun undo(exact: Boolean) {
            val made = checked ?: return
            checked = null
            val seen = saw.toSet()
            presses += {
                last = null
                // A check that wrote nothing is taken back as the one before it is, which WriteEndsTest asks.
                made[0]?.takeIf { it.over != null }?.let { wrote ->
                    val check = chosen.getValue(wrote.mutationId)
                    val to = there(before = check)
                    store(DONE.takeIf { check.stands && to != DONE }, to, seen, exact) { items.takeBack(REF, wrote, KEY) }
                }
            }
        }

        /** Runs [write], which is to queue [to] over [from], or nothing when that is null. */
        private fun store(from: String?, to: String, seen: Set<String>, exact: Boolean, write: () -> Unit) {
            val before = waiting().map { it.mutationId }.toSet()
            val failed = try {
                write()
                false
            } catch (disk: SQLException) {
                assertTrue(told("the store failed"), full)
                true
            }
            val queued = waiting().filter { it.mutationId !in before }
            for (patch in queued) {
                chosen[patch.mutationId] = Choice(patch.from(), patch.to(), seen, drawing)
                log += "${patch.from()}>${patch.to()}"
            }
            if (!exact) return
            val expected = listOfNotNull(from?.takeUnless { full }?.let { it to to })
            assertEquals(told(), expected, queued.map { it.from() to it.to() })
            assertEquals(told(), from != null && full, failed)
        }

        /** The Hub answers all that wait, or to [refuse] the first alone. */
        private fun send(refuse: Boolean, exact: Boolean) {
            for (patch in waiting().let { if (refuse) it.take(1) else it }) {
                val choice = chosen.getValue(patch.mutationId)
                val outcome = when {
                    refuse -> MutationOutcome.REJECTED
                    hub == patch.from() || hub == patch.to() -> MutationOutcome.APPLIED
                    else -> MutationOutcome.CONFLICT
                }
                val behind = chosen.values.any { !it.stands && it.to == choice.from }
                when (outcome) {
                    MutationOutcome.APPLIED -> {
                        if (exact && behind && hub != patch.from()) ended = true
                        val unseen = hub.startsWith("o") && hub != patch.to() && hub !in choice.saw
                        assertTrue(told("$hub was not seen by ${patch.to()}"), !unseen)
                        hub = patch.to()
                        everThere += hub
                        choice.end = End.TAKEN
                    }
                    MutationOutcome.CONFLICT -> {
                        if (exact) {
                            assertTrue(told("a conflict of its own"), behind)
                            ended = true
                        }
                        choice.end = End.LOST
                        choice.at = drawing
                        conflicts += 1
                        unread = true
                        everThere.clear()
                        recorded += choice.to
                    }
                    else -> choice.end = End.REFUSED
                }
                val result = when (outcome) {
                    MutationOutcome.REJECTED -> MutationResult(patch.mutationId, outcome, reason = RejectReason.SCHEMA)
                    MutationOutcome.CONFLICT -> MutationResult(patch.mutationId, outcome, appliedFields = emptyList(), conflictedFields = listOf(KEY))
                    else -> MutationResult(patch.mutationId, outcome)
                }
                sync.onResults(listOf(result))
                log += "$outcome"
            }
        }

        private fun pull() {
            rev += 1
            unread = false
            val row = wireJson.parseToJsonElement("""{"id":"$ITEM","kind":"task","schema_version":1,"title":"$hub","fields":{},"rev":$rev}""")
            sync.beginPull()
            val change = Change(EntityName.ITEM, ITEM, rev, false, row as JsonObject)
            sync.applyPage(ChangesPage(hubId = HUB, epoch = epochId(), changes = listOf(change), nextSince = rev, hasMore = false))
        }

        private fun draw() {
            drawn = items.item(ITEM)!!
            drawing += 1
            saw += drawn.title
        }

        private fun shown(): String = drawn.title

        private fun restore() {
            hub = FIRST
            epoch += 1
            sync.epochChanged(epochId())
            pull()
            for (choice in chosen.values) choice.end = End.WAITS
        }

        private fun disk(fill: Boolean) {
            if (fill == full) return
            full = fill
            val sql = if (fill) "CREATE TRIGGER disk_full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END" else "DROP TRIGGER disk_full"
            db.openHelper.writableDatabase.execSQL(sql)
        }

        private fun waiting(): List<Patch> = sync.nextBatch().map { wireJson.decodeFromString(MutationSerializer, it.body) as Patch }

        private fun Patch.from() = ((set.getValue(KEY).seen as Seen.Value).from as JsonPrimitive).content

        private fun Patch.to() = (set.getValue(KEY).to as JsonPrimitive).content

        private fun epochId() = "e4eaaaf2-d142-41ff-9e1f-%012d".format(epoch)

        private fun told(what: String = "") = "$what, order $seed: $log"
    }

    private companion object {
        const val ORDERS = 1_500
        const val KEY = "title"
        const val FIRST = "v0"
        const val DONE = "done"
        const val HUB = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val ITEM = "00000000-0000-4000-8000-0000000000a1"
        val REF = EntityRef(MutableEntity.ITEM, ITEM)
    }
}
