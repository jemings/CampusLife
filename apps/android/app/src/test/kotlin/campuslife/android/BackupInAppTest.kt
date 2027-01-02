package campuslife.android

import android.Manifest
import android.app.NotificationManager
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import campuslife.android.backup.BackupWaking
import campuslife.android.backup.LateBackup
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.RigGround
import campuslife.android.ui.BACKUP_LIST
import campuslife.android.ui.Copies
import campuslife.android.ui.TestClock
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

/** The backup as the app puts it together: its own store, its own work and its own screens, and GitHub alone in its place (#312). */
@RunWith(AndroidJUnit4::class)
class BackupInAppTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private var now = Instant.parse("2026-03-02T00:00:00Z")
    /** Of the phone, and the days that the test lets pass. */
    private var passed = 0L

    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val gitHub = FakeGitHub()
    private val ground by lazy { RigGround(GitHubRig(gitHub, File(app.noBackupFilesDir, "unused"), TestClock { now })) }
    private val backup get() = app.graph.backup!!

    @Before
    fun begin() {
        awaitUpkeep()
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, TestClock { now }, elapsed = { passed + System.nanoTime() / 1_000_000 }, gitHub = ground)))
        val factory = app.workManagerConfiguration.workerFactory
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(factory).build())
        app.onCreate()
        awaitUpkeep()
    }

    @After
    fun end() = WorkManager.getInstance(app).cancelAllWork().result.get().let {}

    private fun until(what: String, holds: () -> Boolean) {
        val end = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (!holds()) {
            assertTrue("never: $what, but ${backup.copies.value} and ${WorkManager.getInstance(app).getWorkInfosForUniqueWork(BackupWaking.NAME).get()}", System.nanoTime() < end)
            Thread.sleep(10)
        }
    }

    private fun copies(): Copies? = runBlocking { backup.copies.first { it != null } }

    private fun waiting() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(BackupWaking.NAME).get().filterNot { it.state.isFinished }

    private fun makeNote(title: String) = thread { app.graph.items.create(ItemData(kind = ItemKind.NOTE, title = title, fields = JsonObject(emptyMap()))) }.join()

    private fun connect(): FakeGitHub.Repo {
        val repo = gitHub.repo().also { gitHub.install(it) }
        backup.connect()
        until("the page") { backup.state.value.page != null }
        backup.returned(gitHub.approve(backup.state.value.page!!))
        until("it is chosen") { copies() != null && waiting().isNotEmpty() }
        return repo
    }

    private fun runNow() = WorkManagerTestInitHelper.getTestDriver(app)!!.run {
        waiting().single().id.let {
            setInitialDelayMet(it)
            setAllConstraintsMet(it)
        }
    }

    @Test
    fun `a note is in the repository ten minutes later, and at once after a press`() {
        makeNote("첫 메모")
        val repo = connect()
        runNow()
        until("the backup") { copies()!!.last != null }
        assertTrue(repo.files.values.any { "첫 메모" in it })
        assertEquals(0, copies()!!.waits)
        // The screens know a moment before it is stored.
        until("both are kept where no backup goes") { app.noBackupFilesDir.list()!!.filter { "github" in it || "backup" in it }.toSet() == setOf("github-connection", "backup-notes") }

        makeNote("둘째 메모")
        until("the change is seen") { copies()!!.waits == 1 && waiting().isNotEmpty() }
        backup.backUp()
        until("the press") { copies()!!.doing == Copies.Doing.Awaited }
        runNow()
        until("the next backup") { copies()!!.waits == 0 }
        assertTrue(repo.files.values.any { "둘째 메모" in it })
    }

    /** Nothing changed on the phone, and something may have in the repository. */
    @Test
    fun `the daily upkeep has a backup looked for`() {
        connect()
        runNow()
        until("the backup") { copies()!!.last != null && waiting().isEmpty() }
        thread { app.graph.upkeep.run() }.join()
        assertEquals("not twice a day", 0, waiting().size)

        now += Duration.ofDays(1)
        passed += Duration.ofDays(1).toMillis()
        thread { app.graph.upkeep.run() }.join()

        assertEquals(1, waiting().size)
    }

    @Test
    fun `after a week without one home and a notification say it, and the notification opens why`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = app.getSystemService(NotificationManager::class.java)
        val repo = connect()
        repo.visibility = "public"
        now += Duration.ofDays(8)
        passed += Duration.ofDays(8).toMillis()
        thread { app.graph.upkeep.run() }.join()
        val told = notifications.activeNotifications.single { it.id == LateBackup.ID }

        ActivityScenario.launch(MainActivity::class.java).use {
            val late = app.getString(R.string.backup_rows_late)
            compose.waitUntil(30_000) { compose.onAllNodes(hasText(late)).fetchSemanticsNodes().isNotEmpty() }
        }
        ActivityScenario.launch<MainActivity>(shadowOf(told.notification.contentIntent).savedIntent).use {
            compose.waitUntil(30_000) {
                runCatching { compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasText(app.getString(R.string.backup_unfit_public))) }.isSuccess
            }
        }

        repo.visibility = "private"
        backup.backUp()
        until("the press") { copies()!!.doing == Copies.Doing.Awaited }
        runNow()
        until("the backup") { !copies()!!.isLate }
        until("the notification is gone") { notifications.activeNotifications.none { it.id == LateBackup.ID } }
    }
}
