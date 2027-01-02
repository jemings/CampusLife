package campuslife.android.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.LocalCapture
import campuslife.android.data.OutboxRow
import campuslife.android.data.PurgedBlob
import campuslife.android.data.ask
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Repositories
import campuslife.android.github.Unfit
import campuslife.android.github.Wish
import campuslife.android.github.chosen
import campuslife.android.github.tokens
import campuslife.owner.Question
import java.time.Duration
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The backups of a phone one after another, and what it remembers of them (#312, D58). */
@RunWith(AndroidJUnit4::class)
class BackupsTest {
    @get:Rule
    val gitHub = FakeGitHub()

    @get:Rule
    val folder = TemporaryFolder()

    private val rig by lazy { PhoneRig(gitHub, folder.root) }

    @After
    fun close() = rig.close()

    private fun run(): Backups.Ran = runBlocking { rig.backups.run() }

    private fun last(): LastBackup? = runBlocking { rig.backups.observeLast().first() }

    /** Another process of the same phone, which knows what is on the disk. */
    private fun process() {
        rig.backups = rig.process()
    }

    private fun now(): BackupNow? = runBlocking { rig.backups.observe().first() }

    private fun pass(time: Duration) {
        rig.net.now += time
        rig.elapsedMs += time.toMillis()
    }

    @Test
    fun `the rows of the store go into the repository, and the phone says of which state`() {
        rig.write("a")
        rig.write("b")
        rig.delete("a")
        assertEquals(2, now()!!.waits)

        assertEquals(Backups.Ran.ENDED, run())

        assertEquals(rig.rows(), rig.backedUp())
        val last = now()!!.notes.last!!
        assertEquals(Backup(rig.net.head, "2026-03-02T00:00:00.000Z", 3, 2, rig.epoch), last)
        assertEquals(0, now()!!.waits)
        rig.write("b", "changed")
        assertEquals(1, now()!!.waits)
        assertEquals(1, rig.process().let { runBlocking { it.observe().first() }!!.waits })
    }

    @Test
    fun `nothing is asked of GitHub without a repository, nor while another was asked for`() {
        rig.write("a")
        rig.net.connection.wish(Wish.made(1, "other"))
        assertEquals(Backups.Ran.ENDED, run())
        rig.net.connection.disconnect()
        gitHub.asked.clear()
        assertEquals(Backups.Ran.ENDED, run())
        assertNull(now())
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    /** As WorkManager does after ten minutes, or as the network goes. */
    @Test
    fun `a backup that is stopped goes on where it was`() {
        repeat(1_300) { rig.write("id-$it") }
        fun trees() = gitHub.asked.count { it.endsWith("/git/trees") }.also { gitHub.asked.clear() }
        runBlocking {
            val stopped = launch(Dispatchers.IO) { rig.backups.run() }
            gitHub.onTheWayBack = { if (gitHub.asked.last().endsWith("/git/trees")) stopped.cancel(CancellationException("synthetic")) }
            stopped.join()
        }
        gitHub.onTheWayBack = {}
        assertEquals("nothing is sent after it was stopped", 1, trees())
        assertNull(rig.notes!!.last)
        assertNull("no one is under way", now()!!.under)
        assertEquals("why it is not done is known", Halt.Passing.INTERRUPTED, rig.notes!!.halt)

        rig.backups = rig.process()
        assertEquals(Backups.Ran.ENDED, run())

        assertEquals("the two that were left", 2, trees())
        assertEquals(rig.rows(), rig.backedUp())
    }

    @Test
    fun `two at once are one after the other`() {
        repeat(20) { rig.write("id-$it") }
        runBlocking { List(4) { async(Dispatchers.IO) { rig.backups.run() } }.awaitAll() }
        assertEquals("the first commit of the repository, and one backup", 2, rig.net.repo.git.history().size)
        assertEquals(1, gitHub.asked.count { it.startsWith("PATCH") })
    }

    @Test
    fun `each trouble is remembered as what it is, and only what may pass is tried again`() {
        rig.write("a")
        for ((trouble, halt) in listOf(
            GitHubTrouble.Unreached() to Halt.Passing.UNREACHED,
            GitHubTrouble.Offline() to Halt.Passing.CUT_OFF,
            GitHubTrouble.Slow() to Halt.Passing.CUT_OFF,
            GitHubTrouble.NotTrusted() to Halt.Passing.NOT_TRUSTED,
            GitHubTrouble.Down(503) to Halt.Passing.DOWN,
            GitHubTrouble.Strange("synthetic") to Halt.Passing.STRANGE,
            GitHubTrouble.Invalid(null, false) to Halt.Passing.STRANGE,
            GitHubTrouble.Forbidden(403) to Halt.Stopped.FORBIDDEN,
            GitHubTrouble.AppRefused() to Halt.Stopped.FORBIDDEN,
        )) {
            gitHub.instead = { throw trouble }
            assertEquals("$trouble", if (halt is Halt.Passing) Backups.Ran.AGAIN else Backups.Ran.ENDED, run())
            assertEquals(halt, rig.notes!!.halt)
        }
        gitHub.instead = { null }
        run()
        assertNull("a backup ends what was in the way", rig.notes!!.halt)
        rig.net.repo.visibility = "public"
        assertEquals(Backups.Ran.ENDED, run())
        assertEquals(Halt.Unfit(Unfit.PUBLIC), rig.notes!!.halt)
    }

    @Test
    fun `an app that goes wrong says so and does not go round`() {
        rig.write("a")
        rig.phone.close()
        assertEquals(Backups.Ran.ENDED, run())
        assertEquals(Halt.Stopped.FAILED, rig.notes!!.halt)
    }

    /** As when the memory runs out: nothing tries again by itself, and nothing may say that it does. */
    @Test
    fun `an app that runs out of memory says so too`() {
        rig.write("a")
        gitHub.instead = { throw OutOfMemoryError("synthetic") }
        assertEquals(Backups.Ran.ENDED, run())
        assertEquals(Halt.Stopped.FAILED, rig.notes!!.halt)
        assertNull("no one is under way", now()!!.under)
    }

    /** Another process counts its time anew. */
    @Test
    fun `GitHub is asked nothing before the time it named, by the next process neither`() {
        rig.write("a")
        gitHub.instead = { FakeGitHub.answer(429, FakeGitHub.message("slow down"), "retry-after" to "1800") }
        assertEquals(Backups.Ran.AGAIN, run())
        assertEquals(Halt.Passing.LIMITED, rig.notes!!.halt)
        gitHub.instead = { null }
        gitHub.asked.clear()
        rig.backups = rig.process()
        // The client of a new process knows of no limit.
        rig.net.elapsedMs += Duration.ofMinutes(31).toMillis()

        pass(Duration.ofMinutes(29))
        assertEquals(Backups.Ran.AGAIN, run())
        assertEquals(emptyList<String>(), gitHub.asked)
        pass(Duration.ofMinutes(2))
        assertEquals(Backups.Ran.ENDED, run())
        assertEquals(rig.rows(), rig.backedUp())
    }

    @Test
    fun `a clock set back does not keep the backup waiting`() {
        rig.write("a")
        gitHub.instead = { FakeGitHub.answer(429, FakeGitHub.message("slow down"), "retry-after" to "1800") }
        run()
        gitHub.instead = { null }
        rig.net.now -= Duration.ofDays(400)
        rig.net.elapsedMs += Duration.ofHours(1).toMillis()
        assertEquals(Backups.Ran.ENDED, run())
        assertEquals(rig.rows(), rig.backedUp())
    }

    @Test
    fun `requests are a second apart after one that writes, and no more than 900 a minute after one that reads`() {
        rig.write("a")
        run()
        val writes = gitHub.asked.count { !it.startsWith("GET") }
        assertTrue("$writes writes, ${rig.slept.sum()} ms", rig.slept.sum() >= (writes - 1) * 1_000L)
        // What comes after the last request of the one before is not waited for.
        rig.slept.clear()
        gitHub.asked.clear()
        run()
        assertTrue("${gitHub.asked}", gitHub.asked.size > 5 && gitHub.asked.all { it.startsWith("GET") })
        assertTrue("${gitHub.asked.size} reads, ${rig.slept.sum()} ms", rig.slept.sum() * 900 >= (gitHub.asked.size - 1) * 60_000L)
    }

    @Test
    fun `the user's answer is for the backup that was seen`() {
        rig.write("a")
        run()
        rig.net.repo.files["campuslife/backup.json"] = "{"
        run()
        val asked = rig.notes!!.halt as Halt.Asks
        assertEquals(Halt.Asks(Question.UNREADABLE_HEAD, rig.net.head), asked)
        // Another commit came since.
        rig.net.repo.files["README.md"] = "mine"
        rig.backups.goOnFrom(asked.commit)
        assertNull("it was answered", rig.notes!!.halt)
        run()
        assertEquals(Halt.Asks(Question.UNREADABLE_HEAD, rig.net.head), rig.notes!!.halt)
        rig.backups.goOnFrom("0".repeat(40))
        assertNotNull("an answer about another", rig.notes!!.halt)

        rig.backups.goOnFrom(rig.net.head)
        run()

        assertNull(rig.notes!!.halt)
        assertEquals(rig.rows(), rig.backedUp())
        assertNull("it is used up", rig.notes!!.over)
    }

    /** The user ends the connection while a request is under way: nothing more goes, and the connection made since is not touched. */
    @Test
    fun `nothing more is sent once the user has disconnected`() {
        repeat(700) { rig.write("id-$it") }
        gitHub.onTheWayBack = { ask -> if (ask.url.text.endsWith("/git/trees") && ask.method == "POST") rig.net.connection.disconnect() }
        assertEquals(Backups.Ran.ENDED, run())
        assertNull("the connection says so itself", rig.notes?.halt)
        assertEquals("POST /credentials/revoke", gitHub.asked.last())
        assertTrue(rig.net.repo.git.history().none { "campuslife/backup.json" in rig.net.repo.git.filesOf(it) })
    }

    /** What is under way belongs to the repository it began with, and what is known of the other stays as it is. */
    @Test
    fun `another repository chosen in the middle ends the backup to the first`() {
        rig.write("a")
        run()
        val first = rig.notes!!.last
        repeat(700) { rig.write("id-$it") }
        gitHub.chosen = null
        val other = gitHub.repo().also { gitHub.install(it) }
        var chosen: BackupNotes? = null
        gitHub.onTheWayBack = { ask ->
            if (chosen == null && ask.method == "POST" && ask.url.text.endsWith("/git/trees")) {
                Repositories(rig.net.connection.held()).choose("synthetic", other.id)
                // As follow() and the screen do once the connection says so.
                chosen = rig.backups.notes(rig.net.connection.now().chosen!!)
                gitHub.asked.clear()
            }
        }
        val before = rig.net.repo.git.history()

        assertEquals(Backups.Ran.ENDED, run())

        gitHub.onTheWayBack = {}
        assertEquals("it asks for nothing more, of either", emptyList<String>(), gitHub.asked)
        assertEquals(before, rig.net.repo.git.history())
        assertEquals(chosen, BackupNotesFile(rig.notesFile).read(other.id))
        assertEquals("nothing of the first is taken for the other's", BackupNotes(other.id, countedFrom = rig.net.now.toEpochMilli(), before = Before.ONE), chosen)
        assertNotNull(first)

        assertEquals(Backups.Ran.ENDED, run())
        assertEquals(701, other.files.keys.count { it.startsWith("campuslife/rows/") })
        assertEquals(other.git.history().first(), now()!!.notes.last!!.commit)
    }

    /** backup-notes is not in the folder of the database, and stays as that is moved aside. */
    @Test
    fun `the rows of a database that is not the one backed up all wait`() {
        repeat(20) { rig.write("old-$it") }
        run()
        fun counted(epoch: String?, seq: Long): Int {
            rig.phone.db.openHelper.writableDatabase.run {
                execSQL("UPDATE owner SET change_seq = $seq, epoch = '$epoch'")
                execSQL("DELETE FROM created_content")
            }
            rig.backups = rig.process()
            return now()!!.waits
        }
        val epoch = rig.epoch
        assertEquals("as it was", 0, counted(epoch, 20))
        assertEquals("its last writes were lost", 20, counted(epoch, 19))
        assertEquals("a new one", 20, counted("30000000-0000-4000-8000-000000000003", 20))
    }

    @Test
    fun `that there is no backup is known only after a look, and that there was one stays known`() {
        rig.write("a")
        assertEquals(LastBackup.Unknown(isLookedFor = true), last())
        gitHub.instead = { throw GitHubTrouble.Unreached() }
        run()
        assertEquals(LastBackup.Unknown(isLookedFor = true), last())
        gitHub.instead = { ask -> if (ask.method == "POST") throw GitHubTrouble.Offline() else null }
        run()
        assertEquals(LastBackup.None(hadOne = false), last())
        rig.backups = rig.process()
        assertEquals(LastBackup.None(hadOne = false), last())
        gitHub.instead = { null }
        run()
        val made = rig.notes!!.last!!
        assertEquals(LastBackup.Made(made, isLate = false), last())

        // It is looked at before what was known is forgotten, and after.
        gitHub.chosen = null
        rig.net.connection.disconnect()
        assertEquals(LastBackup.Apart(isCertain = true), last())
        rig.backups.forget()
        assertEquals(LastBackup.Apart(isCertain = true), last())
        assertEquals("nothing else is kept", "{\"had_one\":true,\"may_have_had_one\":false}", rig.notesFile.readText())
        rig.backups = rig.process()
        assertEquals(LastBackup.Apart(isCertain = true), last())

        rig.net.connection.returned(gitHub.approve(rig.net.connection.held().begin()))
        val other = gitHub.repo().also { gitHub.install(it) }
        other.files["README.md"] = "mine"
        Repositories(rig.net.connection.held()).choose("synthetic", other.id, evenSo = true)
        assertEquals(LastBackup.Unknown(isLookedFor = true), last())
        gitHub.instead = { ask -> if (ask.method == "POST") throw GitHubTrouble.Offline() else null }
        run()
        assertEquals("the rows are not in this phone alone", LastBackup.None(hadOne = true), last())
    }

    /** The rows may be there: that they are in this phone alone is no longer known (D58). */
    @Test
    fun `a backup that may have been made is still not ruled out after the connection was ended`() {
        rig.write("a")
        gitHub.onTheWayBack = { ask -> if (ask.method == "PATCH") throw GitHubTrouble.Offline() }
        run()
        assertEquals(LastBackup.Unknown(isLookedFor = true), last())
        gitHub.onTheWayBack = {}
        rig.backups = rig.process()
        gitHub.chosen = null
        rig.net.connection.disconnect()
        assertEquals(LastBackup.Apart(isCertain = false), last())
        rig.backups.forget()
        assertEquals(LastBackup.Apart(isCertain = false), last())
        rig.backups = rig.process()
        assertEquals(LastBackup.Apart(isCertain = false), last())
        rig.backups.forget()

        rig.net.connection.returned(gitHub.approve(rig.net.connection.held().begin()))
        val other = gitHub.repo().also { gitHub.install(it) }
        Repositories(rig.net.connection.held()).choose("synthetic", other.id)
        gitHub.instead = { ask -> if (ask.method == "POST") throw GitHubTrouble.Offline() else null }
        run()
        assertEquals("the other holds none, and the first may", LastBackup.None(hadOne = true), last())
        rig.net.connection.disconnect()
        rig.backups.forget()
        assertEquals("still not known", LastBackup.Apart(isCertain = false), last())
    }

    @Test
    fun `a lost note rules no backup out either, and a repository that was seen to hold none does`() {
        rig.write("a")
        run()
        rig.notesFile.delete()
        process()
        assertEquals(LastBackup.Unknown(isLookedFor = true), last())
        rig.net.connection.disconnect()
        rig.backups.forget()
        assertEquals(LastBackup.Apart(isCertain = false), last())

        rig.notesFile.writeText("""{"repository":1,"counted_from":1,"holds_none":true,"had_one":false}""")
        process()
        rig.backups.forget()
        assertEquals(LastBackup.None(hadOne = false), last())
    }

    /** Its message promises the next one: nothing looks before the user has done something. */
    @Test
    fun `that the next backup looks for the last is said only while one comes`() {
        rig.write("a")
        run()
        rig.phone.db.openHelper.writableDatabase.execSQL("UPDATE owner SET epoch = '30000000-0000-4000-8000-000000000003'")
        rig.notesFile.delete()
        process()
        assertEquals(LastBackup.Unknown(isLookedFor = true), last())
        run()
        assertTrue(rig.notes!!.halt is Halt.Asks)
        assertEquals(LastBackup.Unknown(isLookedFor = false), last())
        gitHub.instead = { throw GitHubTrouble.Unreached() }
        run()
        assertEquals(LastBackup.Unknown(isLookedFor = true), last())
    }

    @Test
    fun `notes that cannot be read do not say that there never was a backup`() {
        rig.write("a")
        run()
        rig.notesFile.writeText("{")
        process()
        rig.net.connection.disconnect()
        assertEquals(LastBackup.Apart(isCertain = true), last())
    }

    /** The time of a phone is the user's to set. */
    @Test
    fun `a clock set back keeps neither the daily backup nor the one of a change from coming`() {
        rig.write("a")
        run()
        val chosen = rig.net.connection.now().chosen!!
        assertFalse(rig.backups.isDue())
        rig.backups.waitsSince(chosen)
        rig.net.now -= Duration.ofDays(400)
        assertTrue(rig.backups.isDue())
        assertEquals(rig.net.now.toEpochMilli(), rig.backups.waitsSince(chosen))
    }

    @Test
    fun `another repository ends what was told of the one before`() {
        rig.write("a")
        rig.backups.tellIfLate()
        pass(Duration.ofDays(8))
        rig.backups.tellIfLate()
        assertTrue(rig.notice.stands)
        gitHub.chosen = null
        val other = gitHub.repo().also { gitHub.install(it) }
        Repositories(rig.net.connection.held()).choose("synthetic", other.id)
        assertFalse(now()!!.notes.late)
        assertFalse(rig.notice.stands)
    }

    /** The next backup compares by what is there, so nothing of the notes is needed for it. */
    @Test
    fun `notes that are lost or cannot be read are made anew`() {
        rig.write("a")
        run()
        val last = rig.notes!!.last
        for (lose in listOf({ rig.notesFile.delete() }, { rig.notesFile.writeText("{\"repository\":") }, { rig.notesFile.writeText("{}") }, { rig.notesFile.writeText("[]") })) {
            lose()
            rig.backups = rig.process()
            assertNull(now()!!.notes.last)
            gitHub.asked.clear()
            run()
            assertEquals(last, rig.notes!!.last)
            assertTrue(gitHub.asked.all { it.startsWith("GET ") })
        }
    }

    @Test
    fun `what is remembered comes back as it was`() {
        val file = BackupNotesFile(rig.notesFile)
        val bare = BackupNotes(7, 1)
        val halts = Question.entries.map { Halt.Asks(it, "a") } + Unfit.entries.map(Halt::Unfit) + Halt.Stopped.entries + Halt.Passing.entries + null
        val full = BackupNotes(
            7, 1, Backup("a", "2026-03-02T00:00:00.000Z", 3, 4, "e"), holdsNone = true, before = Before.ONE, halt = null, triedSeq = 5, triedAt = 6, waitsSince = 7, partial = Partial("b", "c"),
            over = "d", quiet = BackupNotes.Quiet(8, 9), late = true, told = true, store = "f",
        )
        for (notes in halts.flatMap { listOf(bare.copy(halt = it), full.copy(halt = it)) } + Before.entries.map { bare.copy(before = it) }) {
            file.write(notes)
            assertEquals(notes, file.read(7))
            assertNull("of another repository", file.read(8))
        }
    }

    // Seven days.

    @Test
    fun `after seven days without a backup the user is told once, until there is one`() {
        rig.write("a")
        run()
        rig.write("b")
        gitHub.instead = { throw GitHubTrouble.Unreached() }
        repeat(6) {
            pass(Duration.ofDays(1))
            run()
            rig.backups.tellIfLate()
        }
        assertEquals(0, rig.notice.told)
        assertFalse(now()!!.notes.late)
        pass(Duration.ofDays(1))
        rig.backups.tellIfLate()
        assertTrue(now()!!.notes.late)
        rig.backups = rig.process()
        pass(Duration.ofDays(1))
        rig.backups.tellIfLate()
        assertEquals(1, rig.notice.told)

        gitHub.instead = { null }
        run()

        assertFalse("it is gone as there is a backup", rig.notice.stands || now()!!.notes.late)
        pass(Duration.ofDays(7))
        rig.backups.tellIfLate()
        assertEquals(2, rig.notice.told)
    }

    @Test
    fun `a backup with nothing new is one too`() {
        rig.write("a")
        repeat(10) {
            run()
            pass(Duration.ofDays(1))
            rig.backups.tellIfLate()
        }
        assertEquals(0, rig.notice.told)
    }

    @Test
    fun `no connection is no failure, and one that ended is`() {
        rig.write("a")
        pass(Duration.ofDays(8))
        rig.net.connection.disconnect()
        rig.backups.forget()
        rig.backups.tellIfLate()
        assertEquals(0, rig.notice.told)

        val other = PhoneRig(gitHub, folder.newFolder())
        other.backups.tellIfLate()
        gitHub.revokeAll()
        runBlocking { other.backups.run() }
        assertNull("the approval has ended", other.net.connection.now().tokens)
        other.net.now += Duration.ofDays(8)
        other.backups.tellIfLate()
        assertEquals(1, other.notice.told)
        other.close()
    }

    @Test
    fun `it is told of later where the app may show nothing, and a clock set back counts anew`() {
        rig.write("a")
        rig.backups.tellIfLate()
        rig.notice.allowed = false
        pass(Duration.ofDays(8))
        rig.backups.tellIfLate()
        assertTrue("home says it all the same", now()!!.notes.late)
        rig.notice.allowed = true
        rig.backups.tellIfLate()
        assertEquals(1, rig.notice.told)

        run()
        rig.net.now -= Duration.ofDays(1_000)
        rig.backups.tellIfLate()
        pass(Duration.ofDays(8))
        rig.backups.tellIfLate()
        assertEquals(2, rig.notice.told)
    }

    /** The table of packages/api-contracts/backup/README.md, "주인의 표와 백업". */
    @Test
    fun `nothing of what is left behind is in any byte that is sent`() {
        val owner = rig.phone.db.ask("SELECT device_id FROM owner").single().single()!!
        rig.write("a", "on the row")
        rig.phone.db.captures().add(LocalCapture("capture-open", draft = """{"id":"capture-open","user_note":"draft-secret"}"""))
        rig.phone.db.owner().put(PurgedBlob("f".repeat(64), 7))
        rig.phone.blobs.mkdirs()
        rig.phone.blobs.resolve("e".repeat(64)).writeText("original-secret")
        rig.phone.db.outbox().add(OutboxRow(mutationId = "mutation-secret", op = "update", entity = "item", entityId = "a", body = "body-secret"))
        val sent = mutableListOf<String>()
        gitHub.instead = { ask ->
            sent += "${ask.method} ${ask.url}"
            val body = ask.body?.open?.invoke()?.use { it.readBytes() }?.decodeToString()
            body?.let { sent += it }
            if (ask.method == "PUT") sent += Base64.getDecoder().decode(Json.parseToJsonElement(body!!).jsonObject.getValue("content").jsonPrimitive.content).decodeToString()
            null
        }
        val tokens = rig.net.connection.now().tokens!!

        run()

        assertTrue(sent.any { "on the row" in it } && sent.size > 10)
        for (apart in listOf(
            owner, "capture-open", "draft-secret", "f".repeat(64), "e".repeat(64), "original-secret", "mutation-secret", "body-secret", tokens.access, tokens.refresh!!, gitHub.secret, rig.phone.folder.path,
        )) assertEquals("$apart is sent", emptyList<String>(), sent.filter { apart in it })
    }

    @Test
    fun `what the user calls the phone is one line of at most 64 characters`() {
        assertEquals("내 폴드8", oneLine(" 내\u202e폴드8\n"))
        assertEquals("a b c", oneLine("a\tb\u2028c"))
        assertEquals("\ud83d\udcf1".repeat(64), oneLine("\ud83d\udcf1".repeat(70)))
        assertEquals("ab", oneLine("a\ud83db"))
        assertNull(oneLine(" \u0000\u2069"))
    }
}
