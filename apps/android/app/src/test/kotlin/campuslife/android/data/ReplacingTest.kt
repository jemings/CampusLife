package campuslife.android.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.owner.BackedRow
import campuslife.owner.BackupFiles
import campuslife.owner.Manifest
import campuslife.owner.Moment
import campuslife.owner.Said
import campuslife.owner.StoredFile
import campuslife.owner.readManifest
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.OriginType
import java.io.File
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** One database takes the place of another whole or not at all, and the other is kept (D60). */
@RunWith(AndroidJUnit4::class)
class ReplacingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()

    /** The process dies where this is thrown. */
    private class Death : RuntimeException()

    private fun start(where: File = folder.root, move: (File, File) -> Unit = ::rename) = Phone(where, time, move = move)

    private fun Phone.course(title: String): String = items.create(ItemData(ItemKind.COURSE, title, fields = CourseFields().toJson()))

    private fun Phone.titles(): List<String> = items.items().map { it.title }.sorted()

    /** What a backup of two records holds: one there is and one that was deleted. */
    private val there = BackedRow("item", "20000000-0000-4000-8000-0000000000a1", 4, """{"all_day":false,"fields":{},"id":"20000000-0000-4000-8000-0000000000a1","kind":"note","rev":4,"schema_version":1,"title":"백업의 기록"}""", null, "0".repeat(64))
    private val gone = BackedRow("item", "20000000-0000-4000-8000-0000000000a2", 7, null, "2026-03-01T00:00:00Z", "1".repeat(64))
    private val backup = Moment("20000000-0000-4000-8000-000000000001", "20000000-0000-4000-8000-000000000002", 7, listOf(there, gone))

    private fun manifest(of: Moment = backup): Manifest =
        BackupFiles(of, Said("옛 휴대폰", "2026-03-01T00:00:00.000Z", null)).manifest.let { readManifest(StoredFile(it.size.toLong()) { it }) }

    private fun Phone.stage(read: (take: (BackedRow) -> Unit) -> Manifest = { take -> backup.rows.forEach(take); manifest() }): Staging.Made =
        runBlocking(Dispatchers.IO) { Staging(ApplicationProvider.getApplicationContext(), store::staging).make(read) }

    private fun Phone.restore(): Staging.Made = stage().also { made ->
        owner.handOver { held -> store.replaceWith(made.folder, Origin(1, "c".repeat(40), made.epoch), held) }
    }

    @Test
    fun `a backup becomes the store of the next start, as a new owner that goes on counting`() {
        val before = start().use { phone ->
            repeat(3) { phone.course("과목 $it") }
            val before = phone.owner.identity()
            phone.restore()
            assertEquals("until the next start", listOf("과목 0", "과목 1", "과목 2"), phone.titles())
            before
        }

        start().use { phone ->
            val now = phone.owner.identity()
            assertEquals(listOf("백업의 기록"), phone.titles())
            assertEquals(listOf(listOf("item", there.id, "4", there.data)), phone.db.ask("SELECT entity, id, rev, data FROM entity_cache"))
            assertEquals(listOf(listOf("item", gone.id, "7", gone.purgedAt)), phone.db.ask("SELECT entity, id, rev, purged_at FROM tombstone"))
            assertEquals(mapOf(there.id to there.contentSha256, gone.id to gone.contentSha256), phone.db.owner().created().associate { it.id to it.contentSha256 })
            assertEquals(backup.hubId to 7L, now.hubId to now.changeSeq)
            assertTrue("$now", now.epoch !in setOf(before.epoch, backup.epoch) && now.deviceId !in setOf(before.deviceId, backup.hubId))
            assertEquals(Origin(1, "c".repeat(40), now.epoch), phone.store.origin())

            phone.course("새 과목")
            assertEquals(8L, phone.owner.identity().changeSeq)
            assertEquals(emptyList<String>(), phone.db.broken())
            assertEquals("told apart from a damaged one", emptyList<StoreFolder.Damaged>(), phone.store.damaged())
            assertEquals(listOf(StoreFolder.Replaced(time.now, 3)), phone.store.replaced())
        }
    }

    @Test
    fun `what was replaced comes back with the epoch it had, and what was written since goes aside`() {
        val before = start().use { phone -> phone.course("전의 과목"); phone.owner.identity().also { phone.restore() } }
        start().use { phone ->
            phone.course("복원한 뒤의 과목")
            time.pass(Duration.ofHours(1))
            assertTrue(phone.owner.handOver { held -> phone.store.bringBack(phone.store.replaced().single().at, held) })
        }

        start().use { phone ->
            assertEquals(listOf("전의 과목"), phone.titles())
            assertEquals(before, phone.owner.identity())
            assertNull("it began on this phone", phone.store.origin())
            assertEquals(listOf(StoreFolder.Replaced(time.now, 3)), phone.store.replaced())

            time.pass(Duration.ofHours(1))
            phone.owner.handOver { held -> phone.store.bringBack(phone.store.replaced().single().at, held) }
        }
        start().use { phone ->
            assertEquals("and there again", listOf("백업의 기록", "복원한 뒤의 과목"), phone.titles())
            assertEquals(Origin(1, "c".repeat(40), phone.owner.identity().epoch), phone.store.origin())
        }
    }

    @Test
    fun `what was replaced in one moment, or after the clock was set back, is all kept with the latest first`() {
        for ((n, back) in listOf(Duration.ZERO, Duration.ZERO, Duration.ofMinutes(1)).withIndex()) {
            time.now -= back
            start().use { phone ->
                // Beside the two records that the backup of the time before brought.
                repeat(maxOf(n, 1)) { phone.course("과목 $it") }
                phone.restore()
            }
        }
        time.now -= Duration.ofMinutes(1)

        start().use { phone ->
            phone.titles()
            assertEquals(listOf(4, 3, 1), phone.store.replaced().map(StoreFolder.Replaced::records))
        }
    }

    @Test
    fun `a replaced database that is damaged is not brought back, and nothing changes`() {
        start().use { phone -> repeat(200) { phone.course("과목 $it") }; phone.restore() }
        start().use { it.owner.identity() }
        val kept = File(folder.root, AppGraph.REPLACED_STORES).listFiles()!!.single()
        File(kept, "owner.db").apply { writeBytes(readBytes().also { bytes -> for (at in 4096 until bytes.size) bytes[at] = 7 }) }

        start().use { phone ->
            assertFalse(phone.owner.handOver { held -> phone.store.bringBack(phone.store.replaced().single().at, held) })
        }

        start().use { assertEquals(listOf("백업의 기록"), it.titles()) }
        assertTrue(kept.exists())
    }

    /** The disk as it is right before and right after each rename, of the restore and of the start after it, each followed by another start. */
    @Test
    fun `wherever a process dies, the next start finds one store or the other whole`() {
        val found = mutableListOf<String>()
        start().use { it.course("전의 과목") }
        fun copy(name: String): File = File(folder.root, "at-$name").also { to ->
            folder.root.listFiles()!!.filterNot { it.name.startsWith("at-") }.forEach { it.copyRecursively(File(to, it.name)) }
        }
        var phase = "restoring"
        val watched = { from: File, to: File ->
            copy("$phase ${from.name} before")
            rename(from, to)
            copy("$phase ${from.name} after")
            Unit
        }

        start(move = watched).use { it.restore() }
        phase = "starting"
        start(move = watched).use { phone -> phone.owner.identity(); phone.store.onArrival {} }
        phase = "bringing back"
        start(move = watched).use { phone -> phone.owner.handOver { held -> phone.store.bringBack(phone.store.replaced().single().at, held) } }

        for (left in folder.root.listFiles()!!.filter { it.name.startsWith("at-") }.sortedBy { it.lastModified() }) {
            val titles = start(left).use { it.titles() }
            assertEquals("the start after that", titles, start(left).use { it.titles() })
            val names = left.list()!!.toSet()
            assertTrue("$names", names.none { it.endsWith("-next") || it.endsWith("-staged") })
            val kept = start(left).use { it.store.replaced().map(StoreFolder.Replaced::records) }
            var arrives = ""
            start(left).use { phone -> phone.store.onArrival { arrives = if (it) ", restored" else ", brought back" } }
            found += "${left.name.removePrefix("at-").replace(Regex("[0-9]{5,}"), "kept")}: $titles, kept $kept$arrives"
        }

        assertEquals(
            listOf(
                "restoring store before: [전의 과목], kept []",
                "restoring store after: [백업의 기록], kept [1], restored",
                "starting owner before: [백업의 기록], kept [1], restored",
                "starting owner after: [백업의 기록], kept [1], restored",
                "starting owner-next before: [백업의 기록], kept [1], restored",
                "starting owner-next after: [백업의 기록], kept [1], restored",
                "bringing back kept before: [백업의 기록], kept [1]",
                "bringing back kept after: [전의 과목], kept [2], brought back",
            ).sorted(),
            found.sorted(),
        )
    }

    @Test
    fun `a backup that turns out not to be whole leaves nothing, and neither does a process that dies over it`() {
        start().use { phone ->
            phone.course("과목")
            assertThrows(Death::class.java) { phone.stage { take -> take(there); throw Death() } }
            assertEquals(emptyList<String>(), phone.store.staging.list()!!.toList())
            assertThrows(IllegalStateException::class.java) { phone.stage { take -> take(there); manifest() } }
            assertEquals(emptyList<String>(), phone.store.staging.list()!!.toList())
            phone.stage()
            assertTrue(phone.store.staging.exists())
        }

        start().use { assertEquals(listOf("과목"), it.titles()) }
        assertEquals(setOf("owner", "owner-made"), folder.root.list()!!.toSet())
    }

    @Test
    fun `what goes with the change is done once, and again where a process died over it`() {
        val done = mutableListOf<String>()
        start().use { phone ->
            phone.course("과목")
            phone.store.onArrival { done += "without a change" }
            phone.restore()
        }
        start().use { phone -> assertThrows(Death::class.java) { phone.store.onArrival { done += "died"; throw Death() } } }
        start().use { phone -> repeat(2) { phone.store.onArrival { done += "done" } } }
        start().use { phone -> phone.store.onArrival { done += "at a later start" } }

        assertEquals(listOf("died", "done"), done)
    }

    /** The user can throw away what "기록이 없는 원본" lists. */
    @Test
    fun `an original that only the replaced rows name is not listed as one without a name, and no clean-up takes it`() {
        val original = start().use { phone ->
            val file = Captures.Incoming({ "원본".byteInputStream() }, Captures.NewFile(AttachmentRole.FILE, CloudPolicy.LOCAL_ONLY))
            phone.captures.capture(campuslife.wire.Origin(OriginType.SHARE), listOf(file))
            phone.restore()
            phone.stored().single()
        }

        start().use { phone ->
            assertFalse(phone.owner.isNamed(original))
            time.pass(Duration.ofDays(100))
            phone.owner.look()
            assertEquals(setOf(original), phone.stored())
            assertEquals(emptyList<String>(), phone.owner.unnamed())
            assertFalse(phone.owner.isUnnamed(original))

            val kept = File(folder.root, AppGraph.REPLACED_STORES).listFiles()!!.single()
            File(kept, "held.json").writeText("{")
            assertEquals("what it holds cannot be told", emptyList<String>(), phone.owner.unnamed())
            assertEquals("the Capture and its file", 2, phone.store.replaced().single().records)
        }
    }

    @Test
    fun `a start that only looks for where the rows are from has them in place`() {
        start().use { phone -> phone.course("과목"); phone.restore() }

        start().use { phone ->
            assertNotEquals(null, phone.store.origin())
            assertEquals(listOf("백업의 기록"), phone.titles())
        }
    }

    private companion object {
        fun rename(from: File, to: File) = check(from.renameTo(to)) { "$from was not renamed" }
    }
}
