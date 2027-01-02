package campuslife.android

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.view.KeyEvent
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.requestFocus
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import campuslife.android.MainActivity.Destination
import campuslife.android.backup.BackupWaking
import campuslife.android.backup.LateBackup
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.RigGround
import campuslife.android.keys.Act
import campuslife.android.keys.CTRL
import campuslife.android.keys.FOLDED_WITH_KEYBOARD
import campuslife.android.keys.UNFOLDED_WITH_KEYBOARD
import campuslife.android.keys.WritingKeys
import campuslife.android.keys.press
import campuslife.android.keys.touchMode
import campuslife.android.search.SearchRig
import campuslife.android.ui.BACKUP_LIST
import campuslife.android.ui.Copies
import campuslife.android.ui.TestClock
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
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
    fun end() {
        // It would go on asking for backups, of the next test's work.
        runBlocking { ReflectionHelpers.getField<CoroutineScope>(app.graph, "scope").coroutineContext.job.cancelAndJoin() }
        WorkManager.getInstance(app).cancelAllWork().result.get()
    }

    private fun readsOnPage(words: String) = compose.waitUntil(30_000) {
        runCatching { compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasText(words, substring = true)) }.isSuccess
    }

    /** The search stands over every screen, and what a backup came to meanwhile is there as it is left (D57). */
    @Test
    @Config(qualifiers = SearchRig.FOLDED)
    fun `the search over the backup's page goes back to how the backup stands now`() {
        makeNote("트리 메모")
        val repo = connect()
        runNow()
        until("the backup") { copies()!!.last != null && waiting().isEmpty() }
        repo.files["campuslife/backup.json"] = "{"
        makeNote("둘째 메모")
        until("the change is seen") { waiting().isNotEmpty() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val rig = SearchRig(compose, app)
            rig.search("트리")
            // As the notification after seven days is pressed.
            scenario.onActivity {
                val launched = it.intent
                it.onNewIntent(Intent(app, MainActivity::class.java).setAction(MainActivity.ACTION_SHOW_BACKUP))
                it.intent = launched
            }
            assertFalse(app.graph.search.searching.value)
            readsOnPage(app.getString(R.string.backup_rows_last).substringBefore("%"))

            rig.search("트리")
            runNow()
            until("the question") { copies()!!.doing is Copies.Doing.Halted }
            rig.back(scenario)
            readsOnPage("저장소에 있는 백업의 정보를 읽을 수 없어 멈췄습니다")

            val goesOn = CountDownLatch(1)
            gitHub.instead = { ask -> if (ask.method == "PATCH") goesOn.await(30, TimeUnit.SECONDS); null }
            rig.search("트리")
            thread { backup.goOnFrom(repo.git.history().first()) }.join()
            until("the answer") { copies()!!.doing == Copies.Doing.Awaited }
            runNow()
            until("it is sent") { (copies()!!.doing as? Copies.Doing.Under)?.run { sent == all && all > 0 } == true }
            rig.back(scenario)
            readsOnPage("백업하고 있습니다")
            goesOn.countDown()
            readsOnPage("그 뒤로 바뀐 기록이 없습니다")
        }
    }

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

    @Test
    @Config(qualifiers = FOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
    fun `the page of the backup works by keys alone, folded`() = byKeysAlone()

    @Test
    @Config(qualifiers = UNFOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
    fun `the page of the backup works by keys alone, unfolded`() = byKeysAlone()

    /** The press, the question with the search over it, the dialog, and the ways out. */
    private fun byKeysAlone() {
        makeNote("트리 메모")
        val repo = connect()
        runNow()
        until("the backup") { copies()!!.last != null && waiting().isEmpty() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun press(code: Int, meta: Int = 0): Boolean {
                compose.waitForIdle()
                var taken = false
                scenario.onActivity {
                    assertEquals("acts that two things on the screen do", emptySet<Act>(), it.doers.doubled)
                    taken = it.press(code, meta)
                }
                compose.waitForIdle()
                return taken
            }
            fun enter(button: Int) {
                val what = hasText(app.getString(button)) and hasClickAction()
                compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(what)
                compose.onNode(what).requestFocus()
                compose.onNode(what).assertIsFocused()
                assertTrue(press(KeyEvent.KEYCODE_ENTER))
            }
            val open = hasText(app.getString(R.string.backup_open)) and hasClickAction()
            fun openPage() {
                compose.onNode(open).performScrollTo().requestFocus()
                assertTrue(press(KeyEvent.KEYCODE_ENTER))
            }
            scenario.onActivity { it.touchMode(false) }
            compose.goTo(Destination.SETTINGS)
            readsOnPage("그 뒤로 바뀐 기록이 없습니다")

            val goesOn = CountDownLatch(1)
            gitHub.instead = { ask -> if (ask.method == "GET") goesOn.await(30, TimeUnit.SECONDS); null }
            enter(R.string.backup_now)
            until("the press") { copies()!!.doing == Copies.Doing.Awaited }
            runNow()
            until("it is under way") { copies()!!.doing is Copies.Doing.Under }
            assertTrue("the page is left meanwhile", press(KeyEvent.KEYCODE_ESCAPE))
            compose.onNode(open).assertExists()
            goesOn.countDown()
            gitHub.instead = { null }
            until("it ends") { copies()!!.doing == Copies.Doing.Nothing }

            repo.files["campuslife/backup.json"] = "{"
            openPage()
            makeNote("둘째 메모")
            until("the change is seen") { waiting().isNotEmpty() }
            runNow()
            until("the question") { copies()!!.doing is Copies.Doing.Halted }
            readsOnPage("읽을 수 없어 멈췄습니다")
            assertTrue(press(KeyEvent.KEYCODE_F, CTRL))
            assertTrue(app.graph.search.searching.value)
            repeat(3) { if (app.graph.search.searching.value) press(KeyEvent.KEYCODE_ESCAPE) }
            assertFalse(app.graph.search.searching.value)
            readsOnPage("읽을 수 없어 멈췄습니다")
            enter(R.string.backup_go_on)
            until("the answer") { copies()!!.doing == Copies.Doing.Awaited }
            runNow()
            until("the next backup") { copies()!!.doing == Copies.Doing.Nothing && copies()!!.waits == 0 }

            enter(R.string.backup_end)
            val asked = hasText(app.getString(R.string.backup_end_ask))
            compose.onNode(asked).assertExists()
            val dialog = ShadowDialog.getLatestDialog()
            compose.runOnUiThread { assertTrue(dialog.press(KeyEvent.KEYCODE_ESCAPE)) }
            compose.waitForIdle()
            compose.onNode(asked).assertDoesNotExist()
            assertTrue("it was not ended", copies() != null)

            press(KeyEvent.KEYCODE_ESCAPE)
            compose.onNode(open).assertExists()
            press(KeyEvent.KEYCODE_ESCAPE)
            scenario.onActivity { assertEquals(Destination.SETTINGS to false, it.shown to it.isFinishing) }
            openPage()
            assertTrue(press(KeyEvent.KEYCODE_1, CTRL))
            scenario.onActivity { assertEquals(Destination.HOME, it.shown) }
        }
    }
}
