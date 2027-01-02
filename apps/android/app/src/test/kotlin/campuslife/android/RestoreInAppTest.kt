package campuslife.android

import android.app.AlarmManager
import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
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
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.RigGround
import campuslife.android.keys.FOLDED_WITH_KEYBOARD
import campuslife.android.keys.UNFOLDED_WITH_KEYBOARD
import campuslife.android.keys.WritingKeys
import campuslife.android.keys.press
import campuslife.android.keys.touchMode
import campuslife.android.search.SearchRig
import campuslife.android.ui.BACKUP_LIST
import campuslife.android.ui.RESTORE_LIST
import campuslife.android.ui.RestoreState
import campuslife.android.ui.TestClock
import campuslife.wire.AssignmentFields
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import java.io.File
import java.time.Instant
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/**
 * The restore as the app puts it together, from the backup's page through the questions and the process that begins anew, with GitHub
 * and the end of the process alone in their places (D60). Each way a user works the phone goes through every page of it.
 */
@RunWith(AndroidJUnit4::class)
class RestoreInAppTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val clock = TestClock { Instant.parse("2026-03-02T00:00:00Z") }
    private var ended = 0

    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val gitHub = FakeGitHub()
    private val ground by lazy { RigGround(GitHubRig(gitHub, File(app.noBackupFilesDir, "unused"), clock)) }

    @Before
    fun begin() {
        awaitUpkeep()
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(graph()))
        val factory = app.workManagerConfiguration.workerFactory
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(factory).build())
        app.onCreate()
        awaitUpkeep()
    }

    private fun graph() = AppGraph(app, clock, elapsed = { System.nanoTime() / 1_000_000 }, gitHub = ground, beginAnew = { ended++ })

    @After
    fun end() {
        // It would go on asking for backups, of the next test's work.
        runBlocking { ReflectionHelpers.getField<CoroutineScope>(app.graph, "scope").coroutineContext.job.cancelAndJoin() }
        WorkManager.getInstance(app).cancelAllWork().result.get()
    }

    /** The process that was to end does, and the system begins the next one. */
    private fun nextProcess() {
        end()
        app.graph.db.close()
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(graph()))
        app.onCreate()
        awaitUpkeep()
    }

    private fun until(what: String, holds: () -> Boolean) {
        val end = System.nanoTime() + 30_000_000_000
        while (!holds()) {
            assertTrue("never: $what, but ${app.graph.restore!!.state.value} and ${app.graph.backup!!.state.value}", System.nanoTime() < end)
            Thread.sleep(10)
        }
    }

    private fun make(data: ItemData) = thread { app.graph.items.create(data) }.join()

    private fun makeNote(title: String) = make(ItemData(kind = ItemKind.NOTE, title = title, fields = JsonObject(emptyMap())))

    private fun titles(): Set<String> {
        var found = emptySet<String>()
        thread { found = app.graph.items.items().mapTo(HashSet()) { it.title } }.join()
        return found
    }

    private fun waiting() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(BackupWaking.NAME).get().filterNot { it.state.isFinished }

    private fun backUp() {
        val before = runBlocking { app.graph.backup!!.copies.first { it != null } }!!.last
        until("a backup is waited for") { waiting().isNotEmpty() }
        WorkManagerTestInitHelper.getTestDriver(app)!!.run { waiting().single().id.let { setInitialDelayMet(it); setAllConstraintsMet(it) } }
        until("the backup") { app.graph.backup!!.copies.value!!.last.let { it != null && it != before } && waiting().isEmpty() }
    }

    private fun connect() {
        gitHub.install(gitHub.repo())
        val backup = app.graph.backup!!
        backup.connect()
        until("the page") { backup.state.value.page != null }
        backup.returned(gitHub.approve(backup.state.value.page!!))
        runBlocking { backup.copies.first { it != null } }
    }

    private fun text(id: Int) = app.getString(id)

    private fun button(words: String) = hasText(words, substring = true) and hasClickAction()

    /** How the user works the phone. */
    private enum class Way { KEYS, TOUCH, READER }

    /** Goes through every page of the restore one [way]. */
    private inner class Walk(private val way: Way, private val scenario: ActivityScenario<MainActivity>) {
        fun sees(list: String, what: SemanticsMatcher) = compose.waitUntil(30_000) {
            runCatching { compose.onNodeWithTag(list).performScrollToNode(what) }.isSuccess
        }

        /** [what] of the page [list] is reached and pressed. */
        fun press(list: String, what: SemanticsMatcher) {
            sees(list, what)
            press(compose.onNode(what))
        }

        fun press(node: SemanticsNodeInteraction) = pressed(node, null)

        private fun pressed(node: SemanticsNodeInteraction, dialog: Dialog?) {
            when (way) {
                Way.KEYS -> {
                    node.requestFocus()
                    node.assertIsFocused()
                    hit(KeyEvent.KEYCODE_ENTER, dialog)
                }
                Way.TOUCH -> node.performTouchInput { click() }
                Way.READER -> {
                    // What a screen reader says of it, and the press it offers.
                    val read = node.fetchSemanticsNode().config
                    assertTrue("$read", read.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.isNotBlank() } && read.getOrNull(SemanticsProperties.Role) != null)
                    node.performSemanticsAction(SemanticsActions.OnClick)
                }
            }
            compose.waitForIdle()
        }

        private fun hit(code: Int, dialog: Dialog?) {
            compose.waitForIdle()
            var taken = false
            scenario.onActivity { taken = if (dialog == null) it.press(code) else dialog.press(code) }
            assertTrue("$code was taken by nobody", taken)
            compose.waitForIdle()
        }

        /** The question [title] is read whole and answered with [answer]. */
        fun answer(title: Int, answer: Int) {
            compose.waitUntil(30_000) { compose.onAllNodes(hasText(text(title))).fetchSemanticsNodes().isNotEmpty() }
            val dialog = ShadowDialog.getLatestDialog()
            pressed(compose.onNode(hasText(text(answer)) and hasClickAction() and isInDialog), dialog)
            compose.onNode(hasText(text(title))).assertDoesNotExist()
        }

        fun back() {
            if (way == Way.KEYS) hit(KeyEvent.KEYCODE_ESCAPE, null) else scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
        }

        private val isInDialog = hasAnyAncestor(isDialog())
    }

    private fun inApp(way: Way, intent: Intent = Intent(app, MainActivity::class.java), does: Walk.() -> Unit) {
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            if (way == Way.KEYS) scenario.onActivity { it.touchMode(false) }
            Walk(way, scenario).does()
        }
    }

    private val anew get() = Intent(app, MainActivity::class.java).setAction(MainActivity.ACTION_SHOW_RESTORE)

    private fun walk(way: Way) {
        makeNote("트리 메모")
        connect()
        backUp()
        makeNote("둘째 메모")
        backUp()
        makeNote("셋째 메모")

        inApp(way) {
            compose.goTo(Destination.SETTINGS)
            // The approval that came back from GitHub has opened the page already.
            sees(BACKUP_LIST, hasText(text(R.string.backup_title)))
            back()
            val open = hasText(text(R.string.backup_open)) and hasClickAction()
            press(compose.onNode(open).performScrollTo())
            press(BACKUP_LIST, hasText(text(R.string.restore_open)) and hasClickAction())
            sees(RESTORE_LIST, hasText("기록 2개", substring = true))
            press(RESTORE_LIST, button(text(R.string.restore_earlier)))
            press(RESTORE_LIST, button("기록 1개"))
            answer(R.string.restore_ask, R.string.restore_ask_not)
            assertEquals(0, ended)
            press(RESTORE_LIST, button("기록 1개"))
            answer(R.string.restore_ask, R.string.restore_ask_press)
            until("the process ends") { ended == 1 }
        }
        nextProcess()
        assertEquals(setOf("트리 메모"), titles())
        until("the phone the backup is of is told at once") { waiting().singleOrNull()?.initialDelayMillis == 0L }

        inApp(way, anew) {
            sees(RESTORE_LIST, hasText("복원했습니다. 이 휴대폰의 기록은 이제 1개", substring = true))
            press(RESTORE_LIST, button("기록 3개"))
            answer(R.string.restore_back_ask, R.string.restore_ask_not)
            press(RESTORE_LIST, button("기록 3개"))
            answer(R.string.restore_back_ask, R.string.restore_back_press)
            until("the process ends again") { ended == 2 }
        }
        nextProcess()
        assertEquals(setOf("트리 메모", "둘째 메모", "셋째 메모"), titles())

        inApp(way, anew) {
            sees(RESTORE_LIST, hasText("되돌렸습니다. 이 휴대폰의 기록은 이제 3개", substring = true))
            back()
            sees(BACKUP_LIST, hasText(text(R.string.backup_title)))
            back()
            compose.onNode(hasText(text(R.string.backup_open)) and hasClickAction()).assertExists()
        }
    }

    @Test
    @Config(qualifiers = FOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
    fun `by keys alone, folded`() = walk(Way.KEYS)

    @Test
    @Config(qualifiers = UNFOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
    fun `by keys alone, unfolded`() = walk(Way.KEYS)

    @Test
    @Config(qualifiers = SearchRig.FOLDED)
    fun `by touch alone, folded`() = walk(Way.TOUCH)

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `by touch alone, unfolded`() = walk(Way.TOUCH)

    @Test
    @Config(qualifiers = SearchRig.FOLDED)
    fun `with a screen reader, folded`() = walk(Way.READER)

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `with a screen reader, unfolded`() = walk(Way.READER)

    /** What the phone keeps of its rows outside the database, and what was open over them. */
    @Test
    fun `no alarm and no open screen is left of the rows before`() {
        makeNote("트리 메모")
        connect()
        backUp()
        var due = ""
        thread {
            val course = app.graph.items.create(ItemData(ItemKind.COURSE, "자료구조", fields = CourseFields().toJson()))
            due = app.graph.items.create(ItemData(ItemKind.ASSIGNMENT, "과제", fields = AssignmentFields(course, reminders = listOf(Instant.parse("2026-03-03T00:00:00Z"))).toJson()))
        }.join()
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        fun alarmsOfIt() = alarms.scheduledAlarms.count { shadowOf(it.operation).savedIntent.dataString.orEmpty().contains(due) }
        assertTrue("an alarm is set", alarmsOfIt() > 0)
        val saved = Bundle()
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup().run {
            get().openItem(due)
            pause().stop().saveInstanceState(saved).destroy()
        }

        val model = app.graph.restore!!
        model.front(true)
        until("the backup is found") { model.state.value.there is RestoreState.There.Found }
        model.restore((model.state.value.there as RestoreState.There.Found).look.newest!!)
        until("the question") { model.state.value.question != null }
        model.confirm()
        until("the process ends") { ended == 1 }
        File(app.filesDir, "recordings").mkdirs()
        File(app.filesDir, "recordings/recovered.json").writeText("""[{"capture_id":"$due","course_id":"$due","started_at_ms":1}]""")
        nextProcess()

        assertEquals(setOf("트리 메모"), titles())
        assertEquals(0, alarmsOfIt())
        assertEquals("the recordings recovered are of the rows before", emptyList<Any>(), app.graph.recordings.recovered.value)
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved).run {
            assertEquals(Destination.HOME, get().shown)
            assertEquals(null, app.graph.agenda.openItem.value)
            pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = SearchRig.FOLDED)
    fun `a phone with nothing on it is led to the restore from home, and one with a note no more`() {
        inApp(Way.TOUCH) {
            press(compose.onNode(button(text(R.string.restore_open))).performScrollTo())
            sees(RESTORE_LIST, hasText(text(R.string.restore_unconnected)))
            press(RESTORE_LIST, button(text(R.string.restore_to_backup)))
            sees(BACKUP_LIST, button(text(R.string.backup_connect)))
            compose.goTo(Destination.HOME)
            makeNote("첫 메모")
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(text(R.string.restore_home))).fetchSemanticsNodes().isEmpty() }
        }
    }
}
