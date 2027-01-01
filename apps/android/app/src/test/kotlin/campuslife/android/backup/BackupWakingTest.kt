package campuslife.android.backup

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import campuslife.android.CampusLifeApplication
import campuslife.android.awaitUpkeep
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Repositories
import campuslife.android.github.Wish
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
    private lateinit var waking: BackupWaking
    private var following = CoroutineScope(Dispatchers.IO)

    @Before
    fun start() {
        awaitUpkeep()
        rig = PhoneRig(gitHub, folder.root)
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(BackupWorkerFactory { rig.backups }).build(),
        )
        work = WorkManager.getInstance(app)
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
    private fun runNow(id: UUID = open()!!.id) = WorkManagerTestInitHelper.getTestDriver(app)!!.let {
        it.setInitialDelayMet(id)
        it.setAllConstraintsMet(id)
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
        assertTrue(runBlocking { waking.isAwaited.first() })
        rig.write("a", "changed")
        Thread.sleep(300)
        assertEquals(pressed.id, open()!!.id)
        runNow()
        until("it is made") { open() == null }
        assertEquals(rig.rows(), rig.backedUp())
        assertFalse(runBlocking { waking.isAwaited.first() })
    }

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
        assertFalse("nothing is kept of it", rig.notesFile.exists())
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
}
