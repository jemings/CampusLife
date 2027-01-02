package campuslife.owner

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The files of a backup and the next commit, as packages/api-contracts/tests/backup_repository.py answers them (D54). */
class BackupTest {
    @Test
    fun `every next fixture is answered as the reference answers it`() {
        val cases = backupFixtures("next")
        assertTrue("${cases.size} fixtures", cases.size >= 25)
        assertEquals("", cases.mapNotNull { (name, case) -> NextCase(name, case).difference() }.joinToString("\n"))
    }

    @Test
    fun `a store is the files of its written fixture, byte for byte`() {
        for ((name, written) in backupFixtures("written")) {
            val files = filesOf(written.getValue("files") as JsonObject)
            val manifest = rowJson(files.getValue(BackupShape.MANIFEST).decodeToString())
            val made = BackupFiles(momentOf(written.getValue("store") as JsonObject, manifest), saidOf(manifest))
            val sent = withManifest(changes(emptyMap(), { path, _ -> error("$path is asked for") }, made), made)
            assertEquals(name, files.mapValues { it.value.decodeToString() }.toSortedMap(), sent.mapValues { it.value?.decodeToString() }.toSortedMap())
        }
    }

    /** GitHub says the sha of its bytes, which are the phone's, and that it is a program: the folder's sha is another for that. */
    @Test
    fun `a row whose file has another mode is sent again`() {
        val rows = (1..40).map { BackedRow("relation", "r-$it", it.toLong(), "{}", null, null) }
        val files = BackupFiles(Moment(ID, ID, 40, rows), Said("phone", "2027-01-02T00:00:00.000Z", null))
        val other = changes(emptyMap(), { path, _ -> error("$path is asked for") }, files).keys.first()
        fun there(path: String, entry: GitEntry) = when {
            path == other -> entry.copy(mode = "100755")
            other.startsWith("$path/") -> entry.copy(sha = "0".repeat(40))
            else -> entry
        }
        val asked = mutableListOf<String>()
        val listing = GitListing { path, _ -> files.folder(path).mapValues { (name, entry) -> there("$path/$name", entry) }.also { asked += path } }

        val top = files.top.mapValues { (name, entry) -> there("${BackupShape.FOLDER}/$name", entry) }
        assertEquals(setOf(other), changes(top, listing, files).keys)
        assertEquals(listOf("campuslife/rows", "campuslife/rows/relation", other.substringBeforeLast('/')), asked)
    }

    /** Of what was not read at one moment, or is not sound, nothing is made that a restore would refuse. */
    @Test
    fun `rows a reader would refuse make no files`() {
        fun row(id: String, rev: Long, entity: String = "attachment", created: String? = null, data: String = "{}") = BackedRow(entity, id, rev, data, null, created)
        fun files(seq: Long, vararg rows: BackedRow) = BackupFiles(Moment(ID, ID, seq, rows.toList()), Said("phone", "2027-01-02T00:00:00.000Z", null))
        assertThrows(Unsound::class.java) { BackupFiles(Moment(ID, ID, 0, emptyList()), Said("two\nlines", "2027-01-02T00:00:00.000Z", null)) }

        assertEquals(2, files(2, row("a", 1), row("b", 2)).count)
        for ((what, make) in listOf<Pair<String, () -> BackupFiles>>(
            "a row that came after change_seq was read" to { files(1, row("a", 1), row("b", 2)) },
            "a row that is missing" to { files(3, row("a", 1), row("b", 2)) },
            "a row that is there and deleted" to { files(2, row("a", 1), BackedRow("attachment", "a", 2, null, null, null)) },
            "a rev that two have" to { files(2, row("a", 2), row("b", 2)) },
            "an Item without the content it was made with" to { files(1, row("a", 1, "item")) },
            "a row longer than a reader takes" to { files(1, row("a", 1, data = "{\"a\":\"${"x".repeat(2_002_000)}\"}")) },
        )) assertThrows(what, Unsound::class.java) { make() }
        for (entity in createdEntities()) assertThrows(entity, Unsound::class.java) { files(1, row("a", 1, entity)) }
        assertEquals(1, files(1, row("a", 1, "item", "0".repeat(64))).count)
    }

    /** The entities whose row the schema refuses without content_sha256. */
    private fun createdEntities(): List<String> = (Contract.file("backup/row.json").node as JsonObject).getValue("allOf").let { it as JsonArray }
        .map { it as JsonObject }.single { "content_sha256" in it["then"].toString() }
        .getValue("if").let { ((it as JsonObject).getValue("properties") as JsonObject).getValue("entity") as JsonObject }
        .getValue("enum").let { it as JsonArray }.map { it.text }.also { assertEquals(4, it.size) }

    @Test
    fun `the limits are those of the contract`() {
        val limits = rowJson(File(System.getProperty("campuslife.backup.fixtures"), "../limits.json").readText())
        assertEquals(
            listOf("manifest_bytes", "row_bytes", "tree_entries", "tree_bytes").map { limits.getValue(it).text.toInt() },
            listOf(BackupShape.MANIFEST_BYTES, BackupShape.ROW_BYTES, BackupShape.TREE_ENTRIES, BackupShape.TREE_BYTES),
        )
    }

    /** What another program or a person may have put where the manifest is. */
    @Test
    fun `a manifest that is not as the contract has it is unreadable, and one of a newer format is known whatever else it says`() {
        val good = """{"backed_up_at":"2027-01-02T00:00:00.000Z","change_seq":1,"device_name":"phone","epoch":"$ID","format":1,"hub_id":"$ID","rows":1}"""
        fun backupOf(text: ByteArray) = Head(emptyMap(), Head.ManifestFile(text.size.toLong()) { text }, { _, _ -> emptyMap() }).backup
        fun backupOf(text: String) = backupOf(text.encodeToByteArray())

        assertEquals(1L, (backupOf(good) as Head.Backup.Said).manifest.rows)
        assertEquals(ID, (backupOf(good.replace(",", " ,\n")) as Head.Backup.Said).manifest.epoch)
        for (broken in listOf(
            "", "null", "[]", good.dropLast(1), good.replace("\"rows\":1", "\"rows\":1,\"rows\":1"), good.replace("\"rows\":1", "\"rows\":1,\"\\u0072ows\":2"),
            good.replace("phone", "pho\nne"), good.replace("phone", "pho\\nne"), good.replace("\"format\":1", "\"format\":\"1\""), good.replace("\"format\":1", "\"format\":0"),
            good.replace("\"format\":1", "\"format\":2.0"), good.replace("\"change_seq\":1", "\"change_seq\":-1"), good.replace(ID, "me"), "\uFEFF$good",
            good.replace("\"rows\":1", "\"rows\":1,\"later\":" + "[".repeat(4_000) + "]".repeat(4_000)),
        )) assertEquals(broken.take(300), Head.Backup.Unreadable, backupOf(broken))
        assertEquals(Head.Backup.Unreadable, backupOf(good.encodeToByteArray() + byteArrayOf(-1)))
        for (newer in listOf("{\"format\":2}", "{\"format\":99999999999999999999}", " ".repeat(10_001))) assertEquals(newer.take(40), Head.Backup.Newer, backupOf(newer))
    }

    private companion object {
        const val ID = "20000000-0000-4000-8000-000000000001"
    }
}
