package campuslife.owner

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is taken back from the files of a commit, as packages/api-contracts/tests/backup_repository.py answers it (D54, D60). */
class RestoringTest {
    private fun differences(kind: String): String = backupFixtures(kind).also { assertTrue("$kind: ${it.size} fixtures", it.size >= 3) }
        .mapNotNull { (name, case) -> ReadCase(name, case).difference() }.joinToString("\n")

    @Test
    fun `what was written comes back`() = assertEquals("", differences("written"))

    @Test
    fun `every backup that is read gives the rows the reference gives`() = assertEquals("", differences("read"))

    @Test
    fun `every backup that is refused is refused for the same reason at the same file`() = assertEquals("", differences("refused"))

    /** The user is told of these before the restore: an app that is older than the one that wrote them refuses every change of them. */
    @Test
    fun `an Item of a newer app cannot be changed, and every other row can`() {
        fun unchangeable(case: JsonObject): List<String> = buildList {
            readBackup(filesOf(case.getValue("files") as JsonObject).mapValues { (_, file) -> StoredFile(file.size.toLong()) { file } }) { if (!canBeChanged(it)) add(it.entity) }
        }
        for ((name, case) in backupFixtures("read") + backupFixtures("written")) {
            assertEquals(name, if (name == "from_a_newer_app") listOf("item") else emptyList<String>(), unchangeable(case))
        }
    }

    /** A restored owner goes on as if nothing had happened: the Hub answered the batch from the same rows. */
    @Test
    fun `a restored owner answers as the Hub does`() {
        for ((name, case) in backupFixtures("answered")) {
            val (kind, file) = case.getValue("backup").text.split('/')
            val backup = backupFixtures(kind).single { it.first == file.removeSuffix(".json") }.second
            val store = restored(filesOf(backup.getValue("files") as JsonObject))
            val vector = OwnerVector(name, "apply", JsonObject(case + ("before" to store.known()) + ("after" to (case.getValue("after") as JsonObject).known())))
            assertEquals(name, emptyList<String>(), vector.differences(::MemoryStore))
        }
    }

    /** An Owner knows its entities alone: the rows of a later one are only the store's. */
    private fun JsonObject.known() = JsonObject(mapValues { (table, rows) ->
        if (table == "change_seq" || table == "answered") rows else JsonArray((rows as JsonArray).filter { Entity.ofWire((it as JsonObject).getValue("entity").text) != null })
    })

    /** GitHub says how long a file is before it is read, and may say less than it then gives. */
    @Test
    fun `a file that is too long by what is said of it is not read, and one that is longer than was said is refused`() {
        val files = filesOf(backupFixtures("written").single { it.first == "small" }.second.getValue("files") as JsonObject)
        val row = files.keys.filter { it.startsWith("campuslife/rows/") }.min()
        val unread = files.mapValues { (path, text) -> if (path == row) StoredFile(2_002_001) { error("it is read") } else StoredFile(text.size.toLong()) { text } }
        assertEquals(Refusal.TOO_LARGE to row, refusalOf(unread))
        assertEquals(Refusal.TOO_LARGE to row, refusalOf(stored(files + (row to ByteArray(2_002_001) { ' '.code.toByte() })).mapValues { StoredFile(1, it.value.read) }))
        val manifest = mapOf(BackupShape.MANIFEST to StoredFile(10_001) { error("it is read") })
        assertEquals(Refusal.TOO_LARGE to BackupShape.MANIFEST, refusalOf(manifest))
    }

    /** What nobody would write takes neither the time nor the memory of the phone. */
    @Test
    fun `a row made to be hard to read is refused in no time`() {
        val said = backupFixtures("written").single { it.first == "small" }.second
        val files = filesOf(said.getValue("files") as JsonObject)
        val path = files.keys.filter { it.startsWith("campuslife/rows/") }.min()
        val begun = System.nanoTime()
        for (hard in listOf(
            "[".repeat(1_000_000), "[".repeat(1_000_000) + "]".repeat(1_000_000), "{\"a\":".repeat(300) + "1" + "}".repeat(300), "1".repeat(2_000_000), "{\"rev\":${"1".repeat(1_900_000)}}",
            "{" + (1..90_000).joinToString(",") { "\"a$it\":[]" } + ",\"a1\":0}",
        )) assertEquals(hard.take(40), Refusal.BROKEN_ROW to path, refusalOf(stored(files + (path to hard.encodeToByteArray()))))
        assertTrue("${(System.nanoTime() - begun) / 1_000_000} ms", System.nanoTime() - begun < 20_000_000_000)
    }

    @Test
    fun `a list of many things is looked through once`() {
        val many = JsonArray((1..300_000).map(::JsonPrimitive))
        assertTrue(Contract.fits(Schema(JsonObject(mapOf("uniqueItems" to JsonPrimitive(true))), "a.json"), many))
        for (twice in listOf(JsonPrimitive(1), JsonPrimitive(1.0), JsonNull)) {
            assertFalse("$twice", Contract.fits(Schema(JsonObject(mapOf("uniqueItems" to JsonPrimitive(true))), "a.json"), JsonArray(many + twice + twice)))
        }
    }

    @Test
    fun `the limits of reading are those of the contract`() {
        val limits = rowJson(File(System.getProperty("campuslife.backup.fixtures"), "../limits.json").readText())
        assertEquals(limits.getValue("data_bytes").text.toInt(), BackupShape.DATA_BYTES)
    }
}
