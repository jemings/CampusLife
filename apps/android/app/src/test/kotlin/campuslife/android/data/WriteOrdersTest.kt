package campuslife.android.data

import android.database.SQLException
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.Progress
import campuslife.wire.TaskFields
import campuslife.wire.wireJson
import kotlin.random.Random
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Edits, a check and its 되돌리기 of one value, in random orders with what draws and stores it, a full disk and the death of the
 * process (#239), against a plain account of the same: the value chosen last. The account knows nothing of the Outbox, of a
 * drawing or of what waits for the store.
 */
@RunWith(AndroidJUnit4::class)
class WriteOrdersTest {
    private val db = memoryDatabase()

    @After
    fun close() = db.close()

    @Test
    fun `each write goes over the last choice that stands, and 되돌리기 puts back the one before its check`() {
        repeat(ORDERS) { seed -> Order(seed, "title").play() }
    }

    /** A text is compared by its hash, and the value a write went over is then known by its hash alone. */
    @Test
    fun `each write of a text goes over the last choice that stands`() {
        repeat(ORDERS) { seed -> Order(seed, "body").play() }
    }

    /** What a write that stands went over, and what it put there. */
    private class Choice(val from: String, val to: String)

    /** One random order, on an empty store. */
    private inner class Order(private val seed: Int, private val key: String) {
        private val random = Random(seed)
        private val log = ArrayList<String>()
        private val steps = if (key == "body") STEPS - "undo" else STEPS

        private val chosen = HashMap<String, Choice>()
        private var there = FIRST

        private val presses = ArrayDeque<() -> Unit>()
        private var checked: Array<UserData.Wrote?>? = null
        private var full = false
        private lateinit var items: UserData
        private lateinit var ref: EntityRef
        private lateinit var drawn: UserData.ItemView

        fun play() {
            db.clearAllTables()
            items = UserData(db)
            val fields = TaskFields(Progress.PLANNED).toJson()
            ref = EntityRef(MutableEntity.ITEM, items.create(ItemData(ItemKind.TASK, FIRST, body = FIRST, fields = fields)))
            draw()
            repeat(random.nextInt(10, 40)) { step(steps.random(random)) }
            disk(false)
            while (presses.isNotEmpty()) presses.removeFirst()()
        }

        private fun step(name: String) {
            log += name
            when (name) {
                "edit" -> press("c${log.size}")
                "back" -> press(FIRST)
                "check" -> if (shown() != DONE) press(DONE, check = true)
                // Another screen of the same value, which leaves the 되돌리기 of this one where it is.
                "elsewhere" -> press(if (random.nextBoolean()) DONE else "e${log.size}", here = false)
                "undo" -> undo()
                "run" -> if (presses.isNotEmpty()) presses.removeFirst()()
                "draw" -> draw()
                "disk" -> disk(!full)
                "dies" -> {
                    presses.clear()
                    checked = null
                    items = UserData(db)
                    draw()
                }
            }
        }

        private fun press(to: String, check: Boolean = false, here: Boolean = true) {
            val on = UserData.Drawn(mapOf(key to JsonPrimitive(shown())), drawn.mark)
            val made = arrayOfNulls<UserData.Wrote>(1)
            if (here) checked = made.takeIf { check }
            presses += {
                val from = there
                val answers = store(needed = from != to) { made[0] = items.patch(ref, on) { mapOf(key to JsonPrimitive(to)) } }
                assertTrue(told("a conflict with itself: $answers"), answers.all { (_, outcome) -> outcome == MutationOutcome.APPLIED })
                if (answers.isNotEmpty() || from == to) there = to
                for ((id, _) in answers) chosen[id] = Choice(from, to)
                stays()
            }
        }

        private fun undo() {
            val made = checked ?: return
            checked = null
            presses += {
                // What was not stored, or was there before the check and not by a write, has nothing to take back.
                made[0]?.let { wrote ->
                    val check = chosen.getValue(wrote.mutationId)
                    val from = there
                    val answers = store(needed = check.from != check.to) { items.takeBack(ref, wrote, key) }
                    if (from == check.to && answers.isNotEmpty()) there = check.from
                    val expected = if (from == check.to) MutationOutcome.APPLIED else MutationOutcome.CONFLICT
                    for ((id, outcome) in answers) {
                        if (from != check.from) assertEquals(told(), expected, outcome)
                        if (outcome == MutationOutcome.APPLIED) chosen[id] = Choice(check.to, check.from)
                    }
                }
                stays()
            }
        }

        /** Runs [write], and gives what the owner took by it: one when it is [needed] and the disk has room, else nothing but a word. */
        private fun store(needed: Boolean, write: () -> Unit): List<Pair<String, MutationOutcome>> {
            val before = db.outbox().all().size
            val failed = try {
                write()
                false
            } catch (disk: SQLException) {
                assertTrue(told("the store failed: $disk"), full)
                true
            }
            val taken = db.outbox().all().drop(before).map { it.mutationId to wireJson.decodeFromString(MutationResult.serializer(), it.result!!).result }
            if (needed) assertEquals(told(), if (full) 0 else 1, taken.size)
            if (needed) assertEquals(told(), full, failed)
            assertTrue(told("$taken"), taken.size <= 1)
            return taken
        }

        /** The row holds the value chosen last. */
        private fun stays() = assertEquals(told(), there, valueOf(items.item(ref.id)!!))

        private fun draw() {
            drawn = items.item(ref.id)!!
        }

        private fun shown(): String = valueOf(drawn)

        private fun valueOf(item: UserData.ItemView) = item.row.getValue(key).jsonPrimitive.content

        /** The disk is full for the Mutation, or later, for the row it changes. */
        private fun disk(fill: Boolean) {
            if (fill == full) return
            full = fill
            val at = if (random.nextBoolean()) "INSERT ON mutation_outbox" else "INSERT ON entity_cache"
            val sql = if (fill) "CREATE TRIGGER disk_full BEFORE $at BEGIN SELECT RAISE(ABORT, 'disk full'); END" else "DROP TRIGGER disk_full"
            db.openHelper.writableDatabase.execSQL(sql)
        }

        private fun told(what: String = "") = "$what, order $seed: $log"
    }

    private companion object {
        const val ORDERS = 1_000
        const val FIRST = "v0"
        const val DONE = "done"
        val STEPS = listOf("edit", "edit", "back", "check", "check", "undo", "elsewhere", "run", "run", "run", "run", "draw", "disk", "dies")
    }
}
