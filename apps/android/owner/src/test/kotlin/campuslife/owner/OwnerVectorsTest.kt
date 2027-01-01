package campuslife.owner

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerVectorsTest {
    private val root = File(checkNotNull(System.getProperty("campuslife.owner.vectors")) { "the build sets campuslife.owner.vectors" })
    private val vectors = OwnerVector.files(root)

    private fun replay(operation: String, newStore: () -> MemoryStore = ::MemoryStore) {
        val asked = vectors.filter { it.operation == operation }
        assertTrue("there is a vector of $operation", asked.isNotEmpty())

        val wrong = asked.mapNotNull { vector ->
            runCatching { vector.differences(newStore) }.getOrElse { listOf(it.stackTraceToString().take(STACK)) }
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
    fun `every media_type vector is answered as the Hub answered it`() = replay("media_type")

    @Test
    fun `every canonical_json vector is answered as the Hub answered it`() = replay("canonical_json")

    @Test
    fun `a store that gives more rows than asked for changes no answer`() {
        replay("apply") { MemoryStore(isGenerous = true) }
        replay("purge") { MemoryStore(isGenerous = true) }
        replay("purge_capture") { MemoryStore(isGenerous = true) }
        replay("expire") { MemoryStore(isGenerous = true) }
    }

    /** A directory added beside these six, and a file that is none of their vectors, is one nobody replays. */
    @Test
    fun `every file of the vectors is replayed`() {
        val replayed = listOf("apply", "purge", "purge_capture", "expire", "media_type", "canonical_json")

        assertEquals(replayed.toSet(), root.listFiles().orEmpty().map { it.name }.toSet())
        assertEquals(root.walk().count { it.isFile }, vectors.count { it.operation in replayed && '/' !in it.name })
    }

    private companion object {
        const val STACK = 1500
    }
}
