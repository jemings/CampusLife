package campuslife.wire.harness

import java.nio.file.Files
import java.nio.file.Paths
import kotlin.io.path.name
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContractHarnessTest {
    @get:Rule
    val out = TemporaryFolder()

    private val root = Paths.get(System.getProperty("campuslife.contract.fixtures"))

    @Test
    fun `every fixture decodes, every valid one encodes, and every vector agrees`() {
        val report = runHarness(root, out.root.toPath())

        assertEquals("", report.problems.joinToString("\n"))
        assertTrue(report.written > 0 && report.forwardRead > 0 && report.vectorsRun > 0)
    }

    @Test
    fun `every vector file of the contract is run, the local_time_rule expansion ones among them`() {
        val vectors = Files.list(root).use { dirs ->
            dirs.iterator().asSequence().filter { it.name !in SCHEMA_FIXTURES }.toList()
        }.sumOf { dir ->
            Files.walk(dir).use { paths -> paths.iterator().asSequence().count { it.name.endsWith(".json") } }
        }

        assertEquals(vectors, runHarness(root, out.root.toPath()).vectorsRun)
        assertTrue(Files.list(root.resolve("time_rule").resolve("expand")).use { it.count() } >= 14)
    }

    private companion object {
        val SCHEMA_FIXTURES = setOf("valid", "forward", "invalid")
    }
}
