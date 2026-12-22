package campuslife.wire.harness

import campuslife.wire.ArtifactBody
import campuslife.wire.wireJson
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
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

    @Test
    fun `every Artifact body goes through the reader the app opens it with`() {
        for (type in listOf("body", "extraction", "identify", "lecture_note", "transcript")) {
            val fixtures = out.newFolder(type).toPath()
            val bodies = fixtures.resolve("valid/artifact/$type").createDirectories()
            bodies.resolve("good.json").writeText("""{"v": 1, "blocks": [{"id": "a", "block_type": "paragraph", "refs": []}]}""")
            bodies.resolve("no_id.json").writeText("""{"v": 1, "blocks": [{"block_type": "paragraph", "refs": []}]}""")

            val report = runHarness(fixtures, out.newFolder("$type-out").toPath())

            assertEquals(type, 1, report.written)
            assertTrue("${report.problems}", report.problems.single().startsWith("valid/artifact/$type/no_id.json"))
        }
    }

    @Test
    fun `a warning read without its count, with another, or made up is not the one written`() {
        val written = wireJson.parseToJsonElement("""[{"code": "inputs_cut", "payload": {"count": 2, "why": "x"}}]""").jsonArray

        assertEquals(written.toList(), rewritten(written, listOf(ArtifactBody.Warning("inputs_cut", 2))))
        for (read in listOf(ArtifactBody.Warning("inputs_cut", null), ArtifactBody.Warning("inputs_cut", 3), ArtifactBody.Warning("cut", 2))) {
            assertNotEquals("$read", written.toList(), rewritten(written, listOf(read)))
        }
        val read = ArtifactBody.Warning("inputs_cut", 2)
        assertThrows(IllegalStateException::class.java) { rewritten(written, listOf(read, read)) }
        assertThrows(IllegalStateException::class.java) { rewritten(written, emptyList()) }
    }

    private companion object {
        val SCHEMA_FIXTURES = setOf("valid", "forward", "invalid")
    }
}
