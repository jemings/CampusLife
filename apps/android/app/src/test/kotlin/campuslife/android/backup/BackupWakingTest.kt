package campuslife.android.backup

import android.annotation.SuppressLint
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.TestDriver
import androidx.work.testing.WorkManagerTestInitHelper
import campuslife.android.CampusLifeApplication
import campuslife.android.R
import campuslife.android.awaitUpkeep
import campuslife.android.data.Origin
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Repositories
import campuslife.android.github.Wish
import campuslife.android.github.chosen
import campuslife.android.ui.BackupCopying
import campuslife.android.ui.BackupState
import campuslife.android.ui.Part
import campuslife.android.ui.Press
import campuslife.android.ui.partsOf
import java.io.File
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** When a backup is made, by the work WorkManager has of it (#312 decision 14). */
@RunWith(AndroidJUnit4::class)
class BackupWakingTest {
    @get:Rule
    val gitHub = FakeGitHub()

    @get:Rule
    val folder = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private lateinit var rig: PhoneRig
    private lateinit var work: WorkManager
    private lateinit var driver: TestDriver
    private lateinit var waking: BackupWaking
    private var following = CoroutineScope(Dispatchers.IO)

    @Before
    fun start() {
        awaitUpkeep()
        phone(folder.root)
    }

    /** A phone of its own, with no work asked for. */
    private fun phone(folder: File) {
        rig = PhoneRig(gitHub, folder)
        val ofApp = WorkManager.getInstance(app) as WorkManagerImpl
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(BackupWorkerFactory { rig.backups }).build(),
        )
        work = WorkManager.getInstance(app)
        driver = WorkManagerTestInitHelper.getTestDriver(app)!!
        // The app itself has no repository here, and as it sees so it cancels the work there is.
        WorkManagerImpl.setDelegate(ofApp)
        process()
    }

    @After
    fun close() {
        following.cancel()
        rig.close()
    }

    private fun process() {
        following.cancel()
        following = CoroutineScope(Dispatchers.IO)
        rig.backups = rig.process()
        waking = BackupWaking({ work }, rig.net.connection, rig.moments, rig.backups, rig.net.clock)
    }

    private fun follow() = following.launch { waking.follow() }

    /** A repository that is new to the phone is backed up to as if everything had changed. */
    private fun begin() = askedAfter { follow() }

    private fun infos(): List<WorkInfo> = work.getWorkInfosForUniqueWork(BackupWaking.NAME).get()

    private fun open(): WorkInfo? = infos().filterNot { it.state.isFinished }.also { assertTrue("$it", it.size <= 1) }.singleOrNull()

    private fun until(what: String, holds: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!holds()) {
            assertTrue("never: $what; ${infos()}", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    /** The work asked for after a [change], in place of the one before. */
    private fun askedAfter(change: () -> Unit): WorkInfo {
        val before = open()?.id
        change()
        until("asked for anew") { open().let { it != null && it.id != before } }
        return open()!!
    }

    private fun minutes(info: WorkInfo) = Duration.ofMillis(info.initialDelayMillis).toMinutes()

    private fun pass(minutes: Long) {
        rig.net.now += Duration.ofMinutes(minutes)
    }

    /** What the phone does as the time and the network have come. */
    private fun runNow(id: UUID = open()!!.id) = driver.run {
        setInitialDelayMet(id)
        setAllConstraintsMet(id)
    }

    @Test
    fun `a backup comes ten minutes after the last change, and no later than an hour after the first`() {
        begin()
        val first = askedAfter { rig.write("a") }
        assertEquals(10, minutes(first))
        assertEquals(NetworkType.CONNECTED, first.constraints.requiredNetworkType)
        for ((at, delay) in listOf(9L to 10L, 18L to 10L, 27L to 10L, 36L to 10L, 45L to 10L, 54L to 6L, 59L to 1L, 61L to 0L)) {
            rig.net.now = java.time.Instant.parse("2026-03-02T00:00:00Z") + Duration.ofMinutes(at)
            assertEquals("after $at minutes", delay, minutes(askedAfter { rig.write("a", "$at") }))
        }
        assertEquals(1, infos().count { !it.state.isFinished })
    }

    @Test
    fun `restored rows are backed up at once, and the changes after that as ever`() {
        rig.origin = Origin(rig.net.repo.id, "c".repeat(40), rig.epoch)
        process()
        assertEquals(0, minutes(begin()))
        assertEquals("until it was tried", 0, minutes(askedAfter { rig.write("a") }))

        runNow()
        until("it is backed up") { rig.notes!!.last != null && open() == null }

        assertEquals(10, minutes(askedAfter { rig.write("b") }))
    }

    @Test
    fun `the work makes the backup, and a change meanwhile is in the next`() {
        val inIt = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        gitHub.instead = { ask ->
            if (ask.method == "PATCH") {
                inIt.countDown()
                goOn.await(20, TimeUnit.SECONDS)
            }
            null
        }
        begin()
        val work = askedAfter { rig.write("a") }
        runNow()
        assertTrue(inIt.await(20, TimeUnit.SECONDS))
        rig.write("b")
        Thread.sleep(200)
        assertEquals("one at a time", work.id, open()!!.id)
        waking.press()
        assertEquals("nor does a press begin another", work.id, open()!!.id)
        goOn.countDown()

        until("the next is asked for") { open().let { it != null && it.id != work.id } }

        assertEquals(1, rig.net.rowsOf(rig.net.head)!!.size)
        runNow()
        until("it is made") { open() == null }
        assertEquals(rig.rows(), rig.backedUp())
        // And with nothing new, none is asked for.
        Thread.sleep(200)
        assertEquals(null, open())
    }

    @Test
    fun `a press is at once, and no change puts it off`() {
        begin()
        askedAfter { rig.write("a") }
        val pressed = askedAfter { waking.press() }
        assertEquals(0, pressed.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, pressed.constraints.requiredNetworkType)
        assertTrue("the system is asked to begin it at once", isExpedited(pressed.id))
        assertTrue(runBlocking { waking.isAwaited.first() })
        rig.write("a", "changed")
        Thread.sleep(300)
        assertEquals(pressed.id, open()!!.id)
        runNow()
        until("it is made") { open() == null }
        assertEquals(rig.rows(), rig.backedUp())
        assertFalse(runBlocking { waking.isAwaited.first() })
    }

    /** What the screen says of the backup, whether "지금 백업" works, and in how many minutes the next try is due, by the clock of the work. */
    private data class Seen(val says: List<Int>, val isFree: Boolean, val dueIn: Long)

    private fun seen(): Seen {
        val copies = runBlocking { BackupCopying(rig.backups, waking).copies.first { it != null }!! }
        val parts = partsOf(BackupState.Using.Fit(rig.net.connection.now().chosen!!, null), copies)
        val due = Duration.ofMillis(open()!!.nextScheduleTimeMillis - System.currentTimeMillis())
        return Seen(
            parts.dropWhile { it != Part.Title(R.string.backup_rows) }.takeWhile { it != Part.Title(R.string.backup_chosen) }.filterIsInstance<Part.Line>().map { it.words.id } - R.string.backup_originals_not,
            parts.filterIsInstance<Part.Button>().single { it.press == Press.Of.BACK_UP }.enabled,
            due.plusSeconds(30).toMinutes().coerceAtLeast(0),
        )
    }

    private fun run() = runBlocking { rig.backups.run() }

    private fun says(): List<String> {
        val copies = runBlocking { BackupCopying(rig.backups, waking).copies.first { it != null }!! }
        return partsOf(BackupState.Using.Fit(rig.net.connection.now().chosen!!, null), copies)
            .filterIsInstance<Part.Line>().map { app.getString(it.words.id, *it.words.of.toTypedArray()) }
    }

    @Test
    fun `a look that found no backup is said on the page`() {
        rig.write("a")
        gitHub.instead = { ask -> if (ask.method == "POST") throw GitHubTrouble.Offline() else null }
        run()
        assertTrue("${says()}", "아직 백업하지 않았습니다." in says())
    }

    /** A press counts until its first try, and a change comes within its ten minutes whatever was tried before (#312 decision 14, D58). */
    @Test
    fun `what the screen says and when the next try is due, for a press or none, each number of tries, the network and a change since`() {
        val none = R.string.backup_rows_unknown
        val soon = R.string.backup_rows_soon
        val awaited = R.string.backup_rows_awaited
        val down = R.string.backup_halt_down
        val unreached = R.string.backup_halt_unreached
        // Without a network no work begins: what was tried there is what lost it on the way.
        val table = mapOf(
            // pressed, tries, online, changed since
            Case(false, 0, true, false) to Seen(listOf(none, soon), true, 10),
            Case(false, 0, true, true) to Seen(listOf(none, soon), true, 10),
            Case(false, 0, false, false) to Seen(listOf(none, soon), true, 10),
            Case(false, 0, false, true) to Seen(listOf(none, soon), true, 10),
            Case(false, 1, true, false) to Seen(listOf(none, down), true, 10),
            Case(false, 1, true, true) to Seen(listOf(none, down), true, 10),
            Case(false, 1, false, false) to Seen(listOf(none, unreached), true, 10),
            Case(false, 1, false, true) to Seen(listOf(none, unreached), true, 10),
            Case(false, 5, true, false) to Seen(listOf(none, down), true, 160),
            Case(false, 5, true, true) to Seen(listOf(none, down), true, 10),
            Case(false, 5, false, false) to Seen(listOf(none, unreached), true, 160),
            Case(false, 5, false, true) to Seen(listOf(none, unreached), true, 10),
            Case(true, 0, true, false) to Seen(listOf(none, awaited), false, 0),
            Case(true, 0, true, true) to Seen(listOf(none, awaited), false, 0),
            Case(true, 0, false, false) to Seen(listOf(none, awaited), false, 0),
            Case(true, 0, false, true) to Seen(listOf(none, awaited), false, 0),
            Case(true, 1, true, false) to Seen(listOf(none, down), true, 10),
            Case(true, 1, true, true) to Seen(listOf(none, down), true, 10),
            Case(true, 1, false, false) to Seen(listOf(none, unreached), true, 10),
            Case(true, 1, false, true) to Seen(listOf(none, unreached), true, 10),
            Case(true, 5, true, false) to Seen(listOf(none, down), true, 160),
            Case(true, 5, true, true) to Seen(listOf(none, down), true, 10),
            Case(true, 5, false, false) to Seen(listOf(none, unreached), true, 160),
            Case(true, 5, false, true) to Seen(listOf(none, unreached), true, 10),
        )
        val cases = listOf(false, true).flatMap { pressed -> listOf(0, 1, 5).flatMap { tries -> listOf(true, false).flatMap { online -> listOf(false, true).map { Case(pressed, tries, online, it) } } } }
        assertEquals(cases, table.keys.toList())
        for ((case, expected) in table) {
            close()
            phone(folder.newFolder())
            begin()
            askedAfter { rig.write("a") }
            if (case.pressed) askedAfter { waking.press() }
            gitHub.instead = { throw if (case.online) GitHubTrouble.Down(503) else GitHubTrouble.Unreached() }
            repeat(case.tries) { before ->
                runNow()
                until("try ${before + 1} of $case") { open()?.runAttemptCount == before + 1 && open()?.state == WorkInfo.State.ENQUEUED }
            }
            gitHub.instead = { null }
            if (case.changed && !(case.pressed && case.tries == 0)) askedAfter { rig.write("b") } else if (case.changed) rig.write("b").also { Thread.sleep(200) }
            assertEquals("$case", expected, seen())
        }
    }

    private data class Case(val pressed: Boolean, val tries: Int, val online: Boolean, val changed: Boolean)

    @SuppressLint("RestrictedApi")
    @Test
    fun `a backup that was stopped in the middle says so, and is no press that waits`() {
        begin()
        askedAfter { rig.write("a") }
        val pressed = askedAfter { waking.press() }
        var left = ""
        gitHub.onTheWayBack = { ask ->
            if ("/git/" in ask.url.text) {
                left = rig.notesFile.readText()
                throw GitHubTrouble.Offline()
            }
        }
        runBlocking { rig.backups.run() }
        gitHub.onTheWayBack = {}
        // The process died there: what it would have written after that is not on the disk.
        rig.notesFile.writeText(left)
        process()
        // WorkManager counts a try as it begins, and has the work wait again.
        specs().incrementWorkSpecRunAttemptCount(pressed.id.toString())
        assertEquals(listOf(R.string.backup_rows_unknown, R.string.backup_halt_interrupted), seen().says)
        assertTrue(seen().isFree)
        runNow()
        until("it is made") { open() == null }
        assertEquals(null, rig.notes!!.halt)
    }

    /** The process died between writing down that the change waits and asking for its backup. */
    @Test
    fun `a change that another process was about to ask for is asked for, also over a retry`() {
        begin()
        askedAfter { rig.write("a") }
        gitHub.instead = { throw GitHubTrouble.Down(503) }
        runNow()
        until("it failed") { open()?.runAttemptCount == 1 && open()?.state == WorkInfo.State.ENQUEUED }
        following.cancel()
        rig.write("b")
        rig.backups.waitsSince(rig.net.connection.now().chosen!!)
        process()
        val asked = askedAfter { follow() }
        assertEquals(10, minutes(asked))
        Thread.sleep(300)
        assertEquals("once", asked.id, open()!!.id)
    }

    /** GitHub named a time: no change has it asked before, and it does not have the work asked for again and again. */
    @Test
    fun `a change while GitHub wants no request waits with the others`() {
        begin()
        askedAfter { rig.write("a") }
        gitHub.instead = { FakeGitHub.answer(429, FakeGitHub.message("slow down"), "retry-after" to "1800") }
        runNow()
        until("it failed") { open()?.runAttemptCount == 1 && open()?.state == WorkInfo.State.ENQUEUED }
        gitHub.instead = { null }
        gitHub.asked.clear()
        rig.net.elapsedMs += Duration.ofHours(1).toMillis()
        val asked = askedAfter { rig.write("b") }
        for (tries in 1..2) {
            runNow()
            until("try $tries") { open()?.runAttemptCount == tries && open()?.state == WorkInfo.State.ENQUEUED }
        }
        process()
        follow()
        Thread.sleep(300)
        assertEquals(emptyList<String>(), gitHub.asked)
        assertEquals(1, infos().count { !it.state.isFinished })
        assertNotNull(asked)
        pass(31)
        runNow()
        until("it is made") { open() == null }
        assertEquals(rig.rows(), rig.backedUp())
    }

    @Test
    fun `an answer whose process died before the press is acted on by the next`() {
        rig.write("a")
        runBlocking { rig.backups.run() }
        rig.net.repo.files["campuslife/backup.json"] = "{"
        rig.write("b")
        runBlocking { rig.backups.run() }
        rig.backups.goOnFrom((rig.notes!!.halt as Halt.Asks).commit)
        process()
        askedAfter { follow() }
        assertEquals(listOf(R.string.backup_rows_last, R.string.backup_rows_wait), seen().says)
        runNow()
        until("it is made") { open() == null }
        assertEquals(rig.rows(), rig.backedUp())
    }

    @SuppressLint("RestrictedApi")
    private fun specs() = (work as WorkManagerImpl).workDatabase.workSpecDao()

    @SuppressLint("RestrictedApi")
    private fun isExpedited(id: UUID): Boolean = specs().getWorkSpec(id.toString())!!.expedited

    @Test
    fun `nothing is asked for without a repository, and what was asked for goes with it`() {
        rig.net.connection.wish(Wish.made(1, "other"))
        follow()
        rig.write("a")
        Thread.sleep(300)
        assertEquals(null, open())
        rig.net.connection.settled(rig.net.connection.now().wish!!)
        until("the wish is settled") { open() != null }

        gitHub.chosen = null
        rig.net.connection.disconnect()

        until("it is cancelled") { open() == null }
        until("nothing is kept of it but that no answer ruled a backup out") { rig.notesFile.readText() == """{"had_one":false,"may_have_had_one":true}""" }
        assertEquals(emptyList<String>(), gitHub.asked.filter { "git" in it })
    }

    @Test
    fun `what stopped a backup does not have it asked for again and again, but a change does, and a new approval`() {
        begin()
        askedAfter { rig.write("a") }
        rig.net.repo.visibility = "public"
        runNow()
        until("it ends") { open() == null }
        Thread.sleep(300)
        assertEquals(null, open())
        askedAfter { rig.write("b") }
        runNow()
        until("it ends") { open() == null }

        rig.net.repo.visibility = "private"
        gitHub.revokeAll()
        askedAfter { rig.write("c") }
        runNow()
        until("the approval has ended") { open() == null && rig.net.connection.now() is campuslife.android.github.Connection.MustRenew }
        askedAfter { rig.net.connection.returned(gitHub.approve(rig.net.connection.held().begin())) }
    }

    @Test
    fun `a failure that may pass is tried again later and later, and another process leaves that as it is`() {
        begin()
        val asked = askedAfter { rig.write("a") }
        gitHub.instead = { throw GitHubTrouble.Unreached() }
        runNow()
        until("it is tried again") { open()?.runAttemptCount == 1 && open()?.state == WorkInfo.State.ENQUEUED }
        assertEquals(asked.id, open()!!.id)
        process()
        follow()
        Thread.sleep(300)
        assertEquals(asked.id, open()!!.id)

        assertNotEquals(asked.id, askedAfter { rig.write("b") }.id)
        // This process asked for that one: the next change puts it off as any other.
        assertEquals(10, minutes(askedAfter { rig.write("c") }))
    }

    @Test
    fun `another process keeps to what was asked for, and asks for what changed without it`() {
        begin()
        val asked = askedAfter { rig.write("a") }
        process()
        pass(5)
        follow()
        Thread.sleep(300)
        assertEquals(asked.id, open()!!.id)
        runNow()
        until("it ends") { open() == null }
        following.cancel()
        rig.write("b")
        process()
        assertEquals(10, minutes(askedAfter { follow() }))
    }

    @Test
    fun `once a day it is looked for changes, whatever there is`() {
        waking.daily()
        val daily = open()!!
        assertEquals(0, daily.initialDelayMillis)
        waking.daily()
        assertEquals("one that waits is enough", daily.id, open()!!.id)
        runNow()
        until("it ends") { open() == null }
        waking.daily()
        assertEquals(null, open())
        pass(21 * 60)
        waking.daily()
        assertEquals(null, open())
        pass(60)
        waking.daily()
        runNow(open()!!.id)
        until("it ends") { open() == null }
        rig.net.connection.disconnect()
        pass(48 * 60)
        waking.daily()
        assertEquals(null, open())
    }

    @Test
    fun `the worker is tried again only for what may pass`() {
        rig.write("a")
        fun run(): Result = runBlocking { TestListenableWorkerBuilder<BackupWorker>(app).setWorkerFactory(BackupWorkerFactory { rig.backups }).build().doWork() }
        gitHub.instead = { throw GitHubTrouble.Offline() }
        assertEquals(Result.retry(), run())
        gitHub.instead = { null }
        assertEquals(Result.success(), run())
        rig.net.repo.archived = true
        assertEquals(Result.success(), run())
    }

    @Test
    fun `another repository is backed up to from the beginning`() {
        begin()
        askedAfter { rig.write("a") }
        runNow()
        until("it ends") { open() == null }
        gitHub.chosen = null
        val other = gitHub.repo().also { gitHub.install(it) }
        askedAfter { Repositories(rig.net.connection.held()).choose("synthetic", other.id) }
        runNow()
        until("it ends") { open() == null }
        assertTrue("campuslife/backup.json" in other.files)
    }

    /** That one stands hours away, and says nothing of the second. */
    @Test
    fun `another repository does not wait for the retry of the first`() {
        follow()
        rig.write("a")
        until("asked for") { open() != null }
        gitHub.instead = { FakeGitHub.answer(503, FakeGitHub.message("synthetic")) }
        for (tries in 1..5) {
            runNow()
            until("try $tries") { open()?.runAttemptCount == tries && open()?.state == WorkInfo.State.ENQUEUED }
        }
        gitHub.instead = { null }
        gitHub.chosen = null
        val other = gitHub.repo().also { gitHub.install(it) }
        val before = open()!!.id
        Repositories(rig.net.connection.held()).choose("synthetic", other.id)
        until("the second has its own") { open().let { it != null && it.id != before } }
        assertEquals(10, open()!!.initialDelayMillis / 60_000)
    }
}
