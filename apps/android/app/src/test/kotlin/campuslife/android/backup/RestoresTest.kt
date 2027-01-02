package campuslife.android.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.backup.RestoreRig.Companion.course
import campuslife.android.backup.RestoreRig.Companion.note
import campuslife.android.backup.RestoreRig.Companion.rows
import campuslife.android.data.ask
import campuslife.android.github.Ask
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitReading.Listed
import campuslife.android.github.Unfit
import campuslife.owner.Question
import campuslife.owner.Refusal
import campuslife.owner.Refused
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** A backup becomes the rows of another phone, whole or not at all (#312, D60). */
@RunWith(AndroidJUnit4::class)
class RestoresTest {
    @get:Rule
    val gitHub = FakeGitHub()

    @get:Rule
    val folder = TemporaryFolder()

    private val rig by lazy { RestoreRig(gitHub, folder.root) }

    @After
    fun close() = rig.close()

    private fun backedUp(): String {
        rig.fill()
        return rig.backUp()
    }

    /** The phone that was to restore is as it was before, and nothing is left beside its database. */
    private fun assertUntouched(what: String, before: Map<String, List<List<String?>>>) {
        assertEquals(what, emptyList<String>(), rig.phone.store.staging.list().orEmpty().toList())
        assertEquals(what, 0, rig.begunAnew)
        rig.start()
        assertEquals(what, before, rig.phone.rows())
        assertEquals(what, emptyList<Any>(), rig.phone.store.replaced())
    }

    @Test
    fun `an empty phone has the rows of the other, and its next backup changes the manifest alone`() {
        val commit = backedUp()
        rig.old.net.asked()

        rig.restore()
        assertEquals(1, rig.begunAnew)
        rig.start()

        assertEquals(rig.old.phone.rows(), rig.phone.rows())
        assertEquals(emptyList<Any>(), rig.phone.store.replaced())
        assertNotEquals(rig.old.epoch, rig.phone.owner.identity().epoch)
        val asked = rig.old.net.asked()
        assertTrue("$asked", asked.none { !it.startsWith("GET ") })
        assertEquals("$asked", 8, asked.size)

        runBlocking { rig.backups.run() }
        val head = rig.old.net.head
        assertEquals(listOf(head, commit), rig.repo.git.history().take(2))
        val (before, now) = rig.repo.git.filesOf(commit) to rig.repo.git.filesOf(head)
        assertEquals(setOf("campuslife/backup.json"), (before.keys + now.keys).filter { before[it] != now[it] }.toSet())
        assertEquals(null, rig.notes!!.halt)
    }

    @Test
    fun `the phone the backup is of stops, as the repository has another's now`() {
        backedUp()
        rig.restore()
        rig.start()
        val restored = rig.old.net.head
        assertEquals("what its next backup goes on from", restored, rig.backups.notes(rig.old.connection.now().let { (it as campuslife.android.github.Connection.Connected).chosen }).over)
        runBlocking { rig.backups.run() }

        rig.old.phone.note("옛 휴대폰의 새 메모")
        runBlocking { rig.old.backups.run() }

        assertEquals(Halt.Asks(Question.ANOTHER_PHONE, rig.old.net.head), rig.old.notes!!.halt)
    }

    @Test
    fun `where another phone backed up since, the restored one asks as any other`() {
        backedUp()
        rig.restore()
        rig.start()
        rig.old.phone.note("옛 휴대폰의 새 메모")
        rig.backUp()

        runBlocking { rig.backups.run() }

        assertEquals(Halt.Asks(Question.ANOTHER_PHONE, rig.old.net.head), rig.notes!!.halt)
    }

    /** The note that lets the user clear the history of a repository the app made. */
    @Test
    fun `that the app made the repository goes on being said`() {
        backedUp()
        rig.repo.files["campuslife/backup.json"] = rig.repo.files.getValue("campuslife/backup.json").dropLast(1) + ""","made_repository_id":${rig.repo.id}}"""
        rig.restore()
        rig.start()

        runBlocking { rig.backups.run() }

        assertTrue(rig.repo.files.getValue("campuslife/backup.json").contains(""""made_repository_id":${rig.repo.id}"""))
    }

    @Test
    fun `what was known of the backups of the rows before says nothing of the restored ones`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        rig.old.connection.now()
        runBlocking { rig.backups.run() }
        assertEquals(Halt.Asks(Question.ANOTHER_PHONE, rig.old.net.head), rig.notes!!.halt)

        rig.restore()
        rig.start()
        runBlocking { rig.backups.run() }
        assertEquals(null, rig.notes!!.halt)
        assertEquals(rig.phone.owner.identity().epoch, rig.notes!!.last!!.epoch)

        rig.phone.owner.handOver { held -> rig.phone.store.bringBack(rig.phone.store.replaced().single().at, held) }
        rig.start()
        assertEquals(listOf("새 휴대폰의 과목"), rig.phone.items.items().map { it.title })
        runBlocking { rig.backups.run() }
        assertEquals("no new rule", Halt.Asks(Question.ANOTHER_PHONE, rig.old.net.head), rig.notes!!.halt)
    }

    /** `.gitattributes` can have `git archive` leave a file out or write another text in its place. */
    @Test
    fun `a file the zip leaves out or has otherwise is fetched by itself`() {
        backedUp()
        val rows = rig.repo.files.keys.filter { it.startsWith("campuslife/rows/") }.sorted()
        rig.repo.git.zips = { path, bytes ->
            when (path) {
                rows[0] -> null
                rows[1] -> bytes + '\n'.code.toByte()
                rows[2] -> bytes.copyOf(3)
                rows[3] -> bytes.copyOf().also { it[5] = 0 }
                else -> bytes
            }
        }
        rig.old.net.asked()

        rig.restore()
        rig.start()

        assertEquals(rig.old.phone.rows(), rig.phone.rows())
        assertEquals(4, gitHub.asked.count { "/git/blobs/" in it })
    }

    @Test
    fun `where GitHub does not list everything at once, every folder is listed`() {
        backedUp()
        rig.repo.files["other/file.txt"] = "synthetic"
        rig.repo.git.truncatesAll = true

        rig.restore()
        rig.start()

        assertEquals(rig.old.phone.rows(), rig.phone.rows())
    }

    @Test
    fun `how large the other files of the repository are is known before they come along`() {
        backedUp()
        rig.repo.files["other/file.txt"] = "x".repeat(1_000)
        val newest = runBlocking { rig.restores.look().newest!! }

        assertEquals(1_000L + README, runBlocking { rig.restores.contentsOf(newest) }.others)
        rig.repo.git.truncatesAll = true
        assertEquals(null, runBlocking { rig.restores.contentsOf(newest) }.others)
    }

    /** The commit's own files are of GitHub's word, and the zip is anything at all. */
    @Test
    fun `a zip that is none, is made to fill the phone or says what is not so takes nothing from the restore`() {
        backedUp()
        val row = rig.repo.files.keys.first { it.startsWith("campuslife/rows/") }
        val bomb = { out: OutputStream ->
            ZipOutputStream(out).run {
                putNextEntry(ZipEntry("top/other"))
                val zeros = ByteArray(1 shl 20)
                repeat(200) { write(zeros) }
                finish()
            }
        }
        val damaged = { out: OutputStream ->
            val zip = ByteArrayOutputStream().also { whole -> ZipOutputStream(whole).run { putNextEntry(ZipEntry("top/other")); write(Random(7).nextBytes(20_000)); finish() } }.toByteArray()
            out.write(zip.also { it.fill(0xff.toByte(), 100, 12_000) })
        }
        val lies = listOf<(OutputStream) -> Unit>(
            {},
            { it.write("<html>synthetic</html>".encodeToByteArray()) },
            bomb,
            damaged,
            { out -> ZipOutputStream(out).run { putNextEntry(ZipEntry("top/$row")); repeat(200) { write(ByteArray(1 shl 20)) }; finish() } },
            { out -> ZipOutputStream(out).run { putNextEntry(ZipEntry("top/../../$row")); write(1); putNextEntry(ZipEntry("/$row")); write(1); finish() } },
            { out -> ZipOutputStream(out).run { putNextEntry(ZipEntry("top/other")); write(1); finish() }.also { out.write(ByteArray(40) { 7 }) } },
        )
        for ((n, lie) in lies.withIndex()) {
            rig.repo.git.archive = lie
            rig.restore()
            rig.start()
            assertEquals("lie $n", rig.old.phone.rows(), rig.phone.rows())
            if (lie == bomb) assertTrue("${rig.repo.git.archiveRead} bytes of the bomb were read", rig.repo.git.archiveRead in 1..60_000)
        }
    }

    @Test
    fun `a backup that is refused changes nothing, whatever the phone holds`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        val before = rig.phone.rows()
        val files = rig.repo.files.toMap()
        val row = files.keys.first { it.startsWith("campuslife/rows/item/") }
        val broken = mapOf<String, (MutableMap<String, String>) -> Unit>(
            "BROKEN_ROW" to { it[row] = it.getValue(row).replace("\"deleted\"", "\"deletet\"") },
            "WRONG_PATH" to { it["campuslife/rows/item/00/${"0".repeat(64)}.json"] = it.remove(row)!! },
            "NOT_WHOLE" to { it.remove(row) },
            "TOO_LARGE" to { it[row] = " ".repeat(2_002_001) },
        )
        for ((why, change) in broken) {
            rig.repo.files.putAll(files)
            change(rig.repo.files)
            val refused = assertThrows(why, Refused::class.java) { rig.restore() }
            assertEquals(Refusal.valueOf(why), refused.why)
            if (why == "TOO_LARGE") assertEquals("it is not fetched", files.keys.count { "/rows/" in it }, rig.steps.filterIsInstance<Restores.Step.Fetching>().last().progress.all)
            assertUntouched(why, before)
            rig.repo.files.clear()
        }
        for ((why, text) in mapOf("NO_BACKUP" to null, "NEWER_FORMAT" to """{"format":2}""", "BROKEN_MANIFEST" to "{}")) {
            rig.repo.files.putAll(files)
            if (text == null) rig.repo.files.remove("campuslife/backup.json") else rig.repo.files["campuslife/backup.json"] = text
            val newest = runBlocking { rig.restores.look().newest!! }
            assertEquals(why, Refusal.valueOf(why) to null, newest.why to newest.said)
            rig.repo.files.clear()
        }
    }

    /** As the user gives it up, as the connection ends and as the process would, at every request and between the rows. */
    @Test
    fun `wherever it ends before the end, the phone is as it was`() {
        backedUp()
        rig.repo.git.zips = { path, bytes -> bytes.takeUnless { path.endsWith("backup.json") } }
        rig.phone.course("새 휴대폰의 과목")
        val before = rig.phone.rows()
        rig.old.net.asked()
        rig.restores.let { runBlocking { it.look(); it.contentsOf(it.look().newest!!) } }
        rig.old.net.asked()
        val whole = mutableListOf<String>()
        gitHub.instead = { whole += it.url.text; null }
        assertThrows(CancellationException::class.java) { rig.restore { throw CancellationException() } }
        assertTrue("$whole", whole.size > 8)
        assertUntouched("given up as it is ready", before)

        for (at in whole.indices) for (ends in listOf<() -> Throwable>({ GitHubTrouble.Offline() }, { CancellationException() })) {
            var count = 0
            gitHub.instead = { ask: Ask -> if (count++ == at) throw ends() else null }
            val thrown = runCatching { rig.restore() }.exceptionOrNull()
            assertTrue("at $at: $thrown", thrown is GitHubTrouble || thrown is CancellationException)
            assertUntouched("ended at ${whole[at].substringAfter("repositories/")}", before)
        }
    }

    @Test
    fun `it is read from a repository that others can see or nobody may write to, and never from one that is gone`() {
        backedUp()
        for ((change, back, why) in listOf(
            Changed({ rig.repo.visibility = "public" }, { rig.repo.visibility = "private" }, Unfit.PUBLIC),
            Changed({ rig.repo.visibility = "internal" }, { rig.repo.visibility = "private" }, Unfit.INTERNAL),
            Changed({ rig.repo.archived = true }, { rig.repo.archived = false }, Unfit.ARCHIVED),
            Changed({ rig.repo.push = false }, { rig.repo.push = true }, Unfit.READ_ONLY),
        )) {
            change()
            assertEquals(why, runBlocking { rig.restores.look() }.open)
            rig.restore()
            rig.start()
            assertEquals("$why", rig.old.phone.rows(), rig.phone.rows())
            back()
        }
        assertEquals(null, runBlocking { rig.restores.look() }.open)
        rig.repo.disabled = true
        assertEquals(Unfit.DISABLED, assertThrows(Unreadable::class.java) { rig.restore() }.why)
        rig.repo.disabled = false
        gitHub.installations.clear()
        assertEquals(Unfit.GONE, assertThrows(Unreadable::class.java) { rig.restore() }.why)
    }

    @Test
    fun `the earlier backups are those that changed the manifest, twenty at a time`() {
        backedUp()
        val first = rig.old.net.head
        repeat(21) { rig.old.phone.note("메모 $it"); rig.old.net.now += java.time.Duration.ofHours(1); rig.backUp() }
        rig.repo.files["other/file.txt"] = "synthetic"
        val newest = runBlocking { rig.restores.look().newest!! }
        assertEquals(rig.old.net.head, newest.commit)

        val (one, two) = runBlocking { rig.restores.earlier(1, newest) to rig.restores.earlier(2, newest) }

        assertEquals(19 to true, one.backups.size to one.more)
        assertEquals(2 to false, two.backups.size to two.more)
        val all = one.backups + two.backups
        assertEquals("none twice, the last first", all.map { it.said!!.at }.toSortedSet().reversed().toList(), all.map { it.said!!.at })
        assertTrue(all.none { it.said == newest.said })
        assertEquals(first, all.last().commit)
        assertEquals("시험용 휴대폰", all.last().said!!.phone)

        rig.restore(all.last())
        rig.start()
        assertEquals(all.last().said!!.changeSeq, rig.phone.owner.identity().changeSeq)
    }

    @Test
    fun `an empty repository and one without a backup have none`() {
        assertEquals(null, runBlocking { rig.restores.look() }.newest)
        assertEquals(0, runBlocking { rig.restores.earlier(1, null) }.backups.size)
        rig.repo.files["README.md"] = "synthetic"
        assertEquals(Refusal.NO_BACKUP, runBlocking { rig.restores.look() }.newest!!.why)
    }

    @Test
    fun `a limit is waited out where the files come one by one`() {
        backedUp()
        rig.repo.git.zips = { _, _ -> null }
        var limits = 2
        gitHub.instead = { if ("/git/blobs/" in it.url.text && limits-- > 0) throw GitHubTrouble.Limited(3) else null }

        rig.restore()

        assertEquals(1, rig.begunAnew)
        assertEquals(6, rig.slept.count { it == 1_000L })
        assertTrue(rig.steps.any { it is Restores.Step.Fetching && it.progress.waits == 3L })
    }

    @Test
    fun `a backup the phone has no room for is not begun`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        val before = rig.phone.rows()
        val newest = runBlocking { rig.restores.look().newest!! }
        val contents = BackupReading.Contents(newest.commit, (1..100).associate { "campuslife/rows/item/00/$it.json" to Listed("0".repeat(40), 2_000_000) }, 0)
        // For the files alone, and not for the database that is made of them.
        rig.room = { 300_000_000 }
        gitHub.asked.clear()

        assertThrows(NoRoom::class.java) { runBlocking { rig.restores.restore(newest, contents, {}) {} } }

        assertEquals(emptyList<String>(), gitHub.asked.filter { "zipball" in it })
        assertUntouched("no room", before)
    }

    @Test
    fun `the database changes only once no recording runs and nothing is being stored`() {
        backedUp()
        for (busy in Busy.entries) {
            rig.busy = busy
            rig.steps.clear()
            val asked = mutableListOf<Busy>()
            var left = 3
            val restores = rig.restoresOver({ rig.busy?.also { asked += it; if (--left == 0) rig.busy = null } })
            runBlocking { restores.look().newest!!.let { restores.restore(it, restores.contentsOf(it), { step -> rig.steps += step }) {} } }
            assertTrue("$busy", Restores.Step.Waiting(busy) in rig.steps)
            assertEquals(3, asked.size)
            rig.start()
        }
    }

    @Test
    fun `what began just before the database would change is waited for`() {
        backedUp()
        val said = ArrayDeque(listOf(null, Busy.WRITING, Busy.WRITING))
        val restores = rig.restoresOver({ if (said.isEmpty()) null else said.removeFirst() })

        runBlocking { restores.look().newest!!.let { restores.restore(it, restores.contentsOf(it), { step -> rig.steps += step }) {} } }

        assertEquals("nothing was replaced while it went on", emptyList<Busy?>(), said)
        assertTrue(Restores.Step.Waiting(Busy.WRITING) in rig.steps)
        assertEquals(1, rig.begunAnew)
    }

    @Test
    fun `an item of a newer app is counted before the database changes`() {
        rig.old.phone.note("메모")
        rig.backUp()
        rig.restore()
        assertEquals(0, rig.newer)
        rig.start()
        val row = rig.repo.files.keys.single { it.startsWith("campuslife/rows/item/") }
        rig.repo.files[row] = rig.repo.files.getValue(row).replace("\"fields\":{}", "\"fields\":{\"mood\":\"좋음\"}")

        rig.restore()

        assertEquals(1, rig.newer)
    }

    @Test
    fun `no backup is made from when it begins until the process ends`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        rig.restore {
            val run = kotlinx.coroutines.withTimeoutOrNull(300) { rig.backups.run() }
            assertEquals(null, run)
        }
        assertFalse(rig.phone.store.staging.list().orEmpty().any())
    }

    private data class Changed(val change: () -> Unit, val back: () -> Unit, val why: Unfit)

    private companion object {
        val README = "이 폴더는 CampusLife 앱이 휴대폰의 기록을 백업하는 자리입니다. 앱이 읽고 쓰므로 여기 있는 파일을 고치거나 지우지 마세요.\n".encodeToByteArray().size
    }
}
