package campuslife.android

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import campuslife.android.MainActivity.Destination
import campuslife.android.github.Connection
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.GitHubUrl
import campuslife.android.github.RigGround
import campuslife.android.github.chosen
import campuslife.android.search.SearchRig
import campuslife.android.search.Shelf
import campuslife.android.search.offMain
import campuslife.android.ui.BACKUP_LIST
import campuslife.android.ui.BACKUP_NAME
import campuslife.android.ui.BackupState
import campuslife.android.ui.CREATE_TITLE
import campuslife.android.ui.GitHubReturnActivity
import campuslife.android.ui.TestClock
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** From the press in the settings to GitHub and back, as the system opens the app, on the folded phone and the unfolded one. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
class GitHubReturnTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val gitHub = FakeGitHub()

    private val ground by lazy { RigGround(GitHubRig(gitHub, File(app.noBackupFilesDir, "unused"), TestClock { Instant.now() })) }
    private val backup get() = app.graph.backup!!

    @Before
    fun begin() = process()

    /** The app as released, in a new process: all it knows is what is on the disk. */
    private fun process() = ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, gitHub = ground)))

    @Test
    fun `GitHub's address opens the app, and no other address of its kind does`() {
        fun opens(address: String): String? =
            app.packageManager.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE), 0)?.activityInfo?.name

        assertEquals(GitHubReturnActivity::class.java.name, opens("campuslife://github?code=a&state=b"))
        assertNull(opens("campuslife://other?code=a&state=b"))
    }

    @Test
    fun `the user presses once, approves, and finds the repository chosen as the phone is unfolded`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.SETTINGS)
            compose.onNode(hasText(app.getString(R.string.backup_open)) and hasClickAction()).performScrollTo().performClick()
            press(R.string.backup_connect)
            val page = awaitPage()
            scenario.becomes(UNFOLDED)
            waitFor(R.string.backup_under_way)

            scenario.comesBack(gitHub.approve(page))

            waitFor(repo.fullName)
            scenario.becomes(AppShellTest.FOLDED)
            waitFor(repo.fullName)
            assertEquals(repo.id, backup.connected.value?.chosen?.repository?.id)
        }
    }

    @Test
    fun `coming back while the search is open over home leaves it, and shows what came of it`() = comesBackInSearch(over = Destination.HOME, ::connect)

    @Test
    fun `coming back while the search is open over the backup's page leaves it, and shows what came of it`() = comesBackInSearch(over = Destination.SETTINGS) {
        compose.onNode(hasText(app.getString(R.string.backup_open)) and hasClickAction()).performScrollTo().performClick()
        press(R.string.backup_connect)
        awaitPage()
    }

    /** With a form half typed in the search, which waits as when any other destination is gone to. */
    private fun comesBackInSearch(over: Destination, connects: () -> GitHubUrl) {
        val repo = gitHub.repo()
        gitHub.install(repo)
        offMain { Shelf(app).task("트리 과제") }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(over)
            val page = connects()
            val rig = SearchRig(compose, app)
            rig.search("트리")
            rig.press("트리 과제")
            rig.press(hasText(app.getString(R.string.item_edit)))
            rig.waitFor(hasTestTag(CREATE_TITLE))
            compose.onNodeWithTag(CREATE_TITLE).performTextReplacement("트리 과제 급함")

            scenario.comesBack(gitHub.approve(page))

            waitFor(repo.fullName)
            assertFalse(app.graph.search.searching.value)
            assertEquals("", app.graph.search.words.value)
            assertEquals(listOf("트리 과제 급함"), app.graph.agenda.creator.waiting.value.values.map { it.draft.title })
            scenario.onActivity { assertEquals(Destination.SETTINGS, it.shown) }
        }
    }

    @Test
    fun `the search opened over the backup's page goes back to it, and another destination does not`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.SETTINGS)
            compose.onNode(hasText(app.getString(R.string.backup_open)) and hasClickAction()).performScrollTo().performClick()
            waitFor(R.string.backup_connect)
            val rig = SearchRig(compose, app)
            rig.search("트리")
            scenario.becomes(UNFOLDED)

            rig.back(scenario)

            waitFor(R.string.backup_connect)

            rig.search("트리")
            compose.goTo(Destination.HOME)
            compose.goTo(Destination.SETTINGS)
            compose.onNode(hasText(app.getString(R.string.backup_open)) and hasClickAction()).assertExists()
        }
    }

    /** The system ended the process while the browser was in front: the address starts the app. */
    @Test
    fun `coming back to an app that is not there opens it on what came of it`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        val page = connect()
        process()

        ActivityScenario.launch<MainActivity>(handedOn(gitHub.approve(page))).use {
            waitFor(repo.fullName)
        }
    }

    @Test
    fun `an address anybody sends changes nothing, and asks GitHub nothing`() {
        for (address in listOf("campuslife://github?code=abc&state=def", "campuslife://github", "campuslife://github?code=a&installation_id=1")) handedOn(address)

        compose.waitUntil(TIMEOUT) { backup.state.value != BackupState.Reading }
        assertEquals(Connection.None, backup.connected.value)
        // One thing is done after another, so the addresses are all done with once this is.
        connect()
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `a name being typed stays as the phone unfolds`() {
        gitHub.install()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.comesBack(gitHub.approve(connect()))
            waitFor(R.string.backup_make_press)
            compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasTestTag(BACKUP_NAME))
            compose.onNodeWithTag(BACKUP_NAME).performTextReplacement("my-copy")

            scenario.becomes(UNFOLDED)

            waitFor("my-copy")
        }
    }

    /** What the screen saves for the system goes to the system's disk. */
    @Test
    fun `no secret is in what the screen saves`() {
        gitHub.install(gitHub.repo())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val page = connect()
            scenario.comesBack(gitHub.approve(page))
            compose.waitUntil(TIMEOUT) { backup.connected.value is Connection.Connected }
            scenario.onActivity { activity ->
                val saved = Bundle()
                InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, saved)
                val said = wordsOf(saved)
                assertTrue(said, "destination=SETTINGS" in said)
                for (secret in listOf("ghu_", "ghr_", "code=", page.text.substringAfter("&state=").substringBefore("&"))) assertFalse(secret in said)
            }
        }
    }

    private fun wordsOf(saved: Any?): String = when (saved) {
        is Bundle -> saved.keySet().joinToString { "$it=${wordsOf(@Suppress("DEPRECATION") saved.get(it))}" }
        is Map<*, *> -> saved.entries.joinToString { "${it.key}=${wordsOf(it.value)}" }
        is Iterable<*> -> saved.joinToString { wordsOf(it) }
        is Array<*> -> saved.joinToString { wordsOf(it) }
        else -> saved.toString()
    }

    /** The press on "GitHub 연결", and the page it opens, where the backup's page is not on the screen: that one opens it itself. */
    private fun connect(): GitHubUrl {
        backup.connect()
        compose.waitUntil(TIMEOUT) { backup.state.value.page != null }
        return backup.state.value.page!!.also { backup.opened() }
    }

    /** What [GitHubReturnActivity], opened with [address], starts in turn. */
    private fun handedOn(address: String): Intent {
        val opened = Robolectric.buildActivity(GitHubReturnActivity::class.java, Intent(Intent.ACTION_VIEW, Uri.parse(address))).create()
        assertTrue(opened.get().isFinishing)
        return shadowOf(app).nextStartedActivity.also {
            assertEquals(MainActivity::class.java.name, it.component?.className)
            assertTrue(it.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0 && it.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
            assertNull("the code goes no further", it.data)
        }
    }

    private fun ActivityScenario<MainActivity>.comesBack(address: String) {
        val intent = handedOn(address)
        // ActivityScenario finds its activity by the intent it launched, which onNewIntent replaces, so that one goes back.
        onActivity {
            val launched = it.intent
            it.onNewIntent(intent)
            it.intent = launched
        }
    }

    private fun awaitPage(): GitHubUrl {
        var started: Intent? = null
        compose.waitUntil(TIMEOUT) { shadowOf(app).nextStartedActivity?.also { started = it } != null }
        return GitHubUrl.of(started!!.dataString!!)!!
    }

    private fun ActivityScenario<MainActivity>.becomes(window: String) {
        RuntimeEnvironment.setQualifiers(window)
        recreate()
        compose.waitForIdle()
    }

    private fun press(id: Int) {
        waitFor(id)
        compose.onNode(hasText(app.getString(id)) and hasClickAction()).performClick()
    }

    private fun waitFor(id: Int) = waitFor(app.getString(id))

    private fun waitFor(words: String) = compose.waitUntil(TIMEOUT) {
        runCatching { compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasText(words, substring = true)) }.isSuccess
    }

    private companion object {
        const val UNFOLDED = "w750dp-h832dp"
        const val TIMEOUT = 10_000L
    }
}
