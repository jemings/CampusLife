package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.owner.AnsweredMutation
import campuslife.owner.OwnerVector
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The app's tables answer as the owner's rules want them to: the vectors of packages/api-contracts, and what always holds after each. */
@RunWith(AndroidJUnit4::class)
class RoomOwnerStoreTest {
    private val root = File(checkNotNull(System.getProperty("campuslife.owner.vectors")) { "the build sets campuslife.owner.vectors" })
    private val db = memoryDatabase()

    @After
    fun close() = db.close()

    private fun replay(operation: String) {
        val asked = OwnerVector.files(root).filter { it.operation == operation }
        assertTrue("there is a vector of $operation", asked.isNotEmpty())

        val wrong = asked.mapNotNull { vector ->
            val store = RoomSeededStore(db)
            runCatching { vector.differences { store } + store.broken() }.getOrElse { listOf(it.stackTraceToString().take(STACK)) }
                .takeIf { it.isNotEmpty() }?.let { "${vector.name}: ${vector.about}\n  " + it.joinToString("\n  ") }
        }

        assertEquals("${wrong.size} of ${asked.size} answered otherwise", "", wrong.joinToString("\n"))
    }

    @Test
    fun `every apply vector is answered as the Hub answered it`() = replay("apply")

    @Test
    fun `every purge vector is answered as the Hub answered it`() = replay("purge")

    @Test
    fun `every purge_capture vector is answered as the Hub answered it`() = replay("purge_capture")

    @Test
    fun `every expire vector is answered as the Hub answered it`() = replay("expire")

    @Test
    fun `a Mutation remembered again loses its content and keeps its place and its time`() {
        val store = RoomSeededStore(db)
        db.outbox().add(answered("m1", "{}", at = 1))
        db.outbox().add(answered("m2", """{"data":{"title":"지워질 것"}}""", at = 2))
        db.outbox().add(answered("m3", "{}", at = 3))

        store.transaction { it.remember(AnsweredMutation("m2", "create", "item", "i", "{}", """{"result":"applied"}""")) }

        assertEquals(
            listOf(listOf("1", "m1", "{}", "1"), listOf("2", "m2", "{}", "2"), listOf("3", "m3", "{}", "3")),
            db.ask("SELECT seq, mutation_id, body, answered_at_ms FROM mutation_outbox ORDER BY seq"),
        )
    }

    @Test
    fun `a Mutation answered for the first time gets the time of its answer`() {
        RoomSeededStore(db).transaction { it.remember(AnsweredMutation("m1", "create", "item", "i", "{}", "{}")) }

        assertEquals(listOf(listOf("${RoomSeededStore.ANSWERED_AT}", "settled")), db.ask("SELECT answered_at_ms, state FROM mutation_outbox"))
    }

    @Test
    fun `without an owner nothing gets a rev`() {
        assertThrows(IllegalStateException::class.java) { RoomSeededStore(db).transaction { it.nextRev() } }
    }

    private fun answered(id: String, body: String, at: Long) =
        OutboxRow(mutationId = id, op = "create", entity = "item", entityId = "i", body = body, result = """{"result":"applied"}""", answeredAtMs = at)

    private companion object {
        const val STACK = 1500
    }
}
