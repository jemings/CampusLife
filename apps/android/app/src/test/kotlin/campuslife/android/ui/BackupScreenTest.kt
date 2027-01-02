package campuslife.android.ui

import android.app.Application
import android.content.Intent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.backup.Backup
import campuslife.android.backup.Halt
import campuslife.android.backup.LastBackup
import campuslife.android.github.Connection
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubRig
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.Repositories
import campuslife.android.github.Unfit
import campuslife.android.github.Unhurried
import campuslife.android.github.chosen
import campuslife.owner.Question
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** "데이터 백업" as the user reads and presses it. */
@RunWith(AndroidJUnit4::class)
class BackupScreenTest {
    private val clock = TestClock { Instant.parse("2027-01-02T03:00:00Z") }

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val gitHub = FakeGitHub(clock)

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val rig by lazy { GitHubRig(gitHub, File(folder.root, "connection"), clock) }
    private val connection by lazy { rig.process(Unhurried(gitHub) { 0 }) }
    private val model by lazy {
        BackupModel(connection, CoroutineScope(Dispatchers.Unconfined), copying)
    }

    /** The backups, as far as the screen sees them. */
    private val copying = object : Copying {
        override val copies = MutableStateFlow<Copies?>(null)
        override val last = MutableStateFlow<LastBackup?>(null)
        val pressed = mutableListOf<String>()

        override fun backUp() {
            pressed += "now"
        }

        override fun goOnFrom(commit: String) {
            pressed += "from $commit"
        }
    }

    private fun halted(why: Halt) = Copies(Backup("a", "2026-03-04T15:30:00.000Z", 5, 4, "e"), 3, Copies.Doing.Halted(why))

    @Test
    fun `the backup is pressed for, and how it goes is read`() {
        gitHub.install(gitHub.repo())
        approved()
        copying.copies.value = Copies(null, 3, Copies.Doing.Nothing, holdsNone = true)
        reads("백업을 기다리는 기록: 3개")
        press(R.string.backup_now)
        assertEquals(listOf("now"), copying.pressed)

        copying.copies.value = Copies(null, 3, Copies.Doing.Under(500, 701))
        reads("파일 701개 가운데 500개를 올렸습니다")
        find(text(R.string.backup_now)).assertIsNotEnabled()
        copying.copies.value = Copies(Backup("a", "2026-03-04T15:30:00.000Z", 5, 700, "e"), 0, Copies.Doing.Nothing)
        reads("마지막 백업: 2026-03-05 00:30, 기록 700개")
        reads(R.string.backup_originals_not)
    }

    @Test
    fun `a question is answered for the backup it is about`() {
        gitHub.install(gitHub.repo())
        approved()
        copying.copies.value = halted(Halt.Asks(Question.ANOTHER_PHONE, "c0mm1t"))
        reads("다른 휴대폰이 쓴 백업이 있어 멈췄습니다")
        compose.onNode(hasText("복원") and hasClickAction()).assertDoesNotExist()
        press(R.string.backup_go_on)
        assertEquals(listOf("from c0mm1t"), copying.pressed)
    }

    @Test
    fun `a press for a backup is one like another, and what was said before is over`() {
        gitHub.install(gitHub.repo())
        approved()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        press(R.string.backup_look)
        reads(R.string.backup_trouble_offline)
        copying.copies.value = Copies(null, 3, Copies.Doing.Nothing)

        press(R.string.backup_now)

        assertEquals(listOf("now"), copying.pressed)
        assertFalse(shows(R.string.backup_trouble_offline))
    }

    /** GitHub is asked for the screen as the backup stops, which would say "비공개 저장소입니다" above why. */
    @Test
    fun `what the backup finds of the repository the open screen says too`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approved()
        reads(R.string.backup_chosen_private)
        repo.visibility = "public"
        copying.copies.value = halted(Halt.Unfit(Unfit.PUBLIC))

        reads(R.string.backup_unfit_public)
        assertFalse(shows(R.string.backup_chosen_private))
        compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasText(text(R.string.backup_end)))
        compose.onNode(hasText(text(R.string.backup_now))).assertDoesNotExist()
    }

    /** As the work in the background asks GitHub, with no press on the screen. */
    @Test
    fun `an approval that ends in the background is over on the open screen too`() {
        gitHub.install(gitHub.repo())
        approved()
        gitHub.revokeAll()
        compose.runOnIdle { assertThrows(GitHubTrouble.Ended::class.java) { Repositories(connection.held()).standing() } }

        reads(R.string.backup_renew)
        press(R.string.backup_renew_press)
        assertEquals("github.com", browser()?.data?.host)
    }

    @Test
    fun `before the press the user reads what goes there, how it lies there, and that the phone stays the original`() {
        show()

        reads("비공개 저장소 하나")
        reads("AI로 보내지 않음")
        reads("암호화하지 않고")
        reads("2단계 인증")
        reads("녹음·사진·파일 원본은 아직 백업하지 않습니다. 이 휴대폰에만 있습니다.")
        reads("지운 기록도 앞서 올린 백업에는 남습니다")
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `the press opens GitHub's page in a browser, in a task of its own`() {
        show()
        press(R.string.backup_connect)

        val started = browser()!!
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("github.com", started.data?.host)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        // Only a browser answers for every address, and not an app that took GitHub's.
        assertEquals("http:", started.selector?.data.toString())
        reads(R.string.backup_under_way)
    }

    @Test
    fun `where there is no browser it says so, and the press can be made again`() {
        shadowOf(context).checkActivities(true)
        show()
        press(R.string.backup_connect)

        reads(R.string.backup_said_no_browser)
        assertFalse("nobody is at GitHub", shows(R.string.backup_under_way))
        find(text(R.string.backup_under_way_again)).assertIsEnabled()
    }

    @Test
    fun `an approval with the app installed nowhere goes on to the page that installs it`() {
        show()
        press(R.string.backup_connect)
        val page = (model.connected.value as Connection.UnderWay).let { browser()!!.dataString!! }
        compose.runOnIdle { model.returned(gitHub.approve(GitHubUrl.of(page)!!)) }

        compose.waitForIdle()
        assertEquals(GitHubConnection.INSTALL.text, browser()?.dataString)
        reads(R.string.backup_install)
        press(R.string.backup_install_make)
        assertEquals("https://github.com/new?name=campuslife-backup&visibility=private&owner=@me", browser()?.dataString)
    }

    @Test
    fun `of several one is searched and pressed, and one that cannot be used says why`() {
        val open = gitHub.repo("zzz-open").apply { visibility = "public" }
        val notes = gitHub.repo("my-notes")
        gitHub.install(open, notes, *Array(60) { gitHub.repo("r%02d".format(it)) })
        approved()

        compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasTestTag(BACKUP_SEARCH))
        compose.onNodeWithTag(BACKUP_SEARCH).performTextInput("ZZZ")
        compose.onNode(hasText(open.fullName)).assertExists()
        compose.onNode(hasText(open.fullName) and hasClickAction()).assertDoesNotExist()
        compose.onNode(hasText(text(R.string.backup_unfit_public))).assertExists()
        compose.onNodeWithTag(BACKUP_SEARCH).performTextReplacement("없는 이름")
        compose.onNode(hasText("없는 이름’ 글자가", substring = true)).assertExists()
        compose.onNodeWithTag(BACKUP_SEARCH).performTextReplacement("my-")
        compose.onNode(hasText(notes.fullName) and hasClickAction()).assertHeightIsAtLeast(48.dp).performClick()

        assertEquals(notes.id, model.connected.value?.chosen?.repository?.id)
        reads(notes.fullName)
        reads("GitHub 계정: ${gitHub.user.login}")
    }

    @Test
    fun `a new repository is made under the name that is offered, or another`() {
        gitHub.install()
        approved()
        reads(R.string.backup_none_seen)
        find(hasText("campuslife-backup"))
        compose.onNodeWithTag(BACKUP_NAME).performTextReplacement("school-copy")
        press(R.string.backup_make_press)

        assertEquals("${gitHub.user.login}/school-copy", model.connected.value?.chosen?.repository?.name)
        reads(R.string.backup_chosen_made)
    }

    @Test
    fun `a repository that holds other things is told of, and a new one stands beside it`() {
        gitHub.install(gitHub.repo("diary", files = arrayOf("a.md")))
        approved()

        reads("이미 다른 자료가 있습니다")
        find(text(R.string.backup_make_press)).assertIsEnabled()
        press(R.string.backup_other_use)
        reads(R.string.backup_chosen)
    }

    @Test
    fun `an app that sees every repository leads to GitHub's page that narrows it`() {
        gitHub.install(gitHub.repo(), all = true)
        approved()

        reads(R.string.backup_narrow)
        press(R.string.backup_narrow_open)
        assertEquals("https://github.com/settings/installations/${gitHub.installations.single().id}", browser()?.dataString)
    }

    /** As the sentence says: a browser is installed, and the press made again. */
    @Test
    fun `what was said goes as the button beside it opens GitHub's page`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approved()
        shadowOf(context).checkActivities(true)
        press(R.string.backup_more)
        reads(R.string.backup_said_no_browser)

        shadowOf(context).checkActivities(false)
        press(R.string.backup_more)

        assertEquals(GitHubConnection.INSTALL.text, browser()?.dataString)
        assertFalse(shows(R.string.backup_said_no_browser))
    }

    @Test
    fun `a chosen repository that is public now says that nothing goes there`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        repo.visibility = "private"
        approved()
        repo.visibility = "public"
        press(R.string.backup_look)

        reads(R.string.backup_unfit_public)
        reads(R.string.backup_unfit_now)
        compose.onNode(hasText(text(R.string.backup_chosen_private))).assertDoesNotExist()

        repo.visibility = "private"
        press(R.string.backup_look)
        reads(R.string.backup_chosen_private)
        gitHub.instead = { throw GitHubTrouble.Offline() }
        press(R.string.backup_look)
        reads(R.string.backup_trouble_offline)
        reads(R.string.backup_standing_not_told)
        compose.onNode(hasText(text(R.string.backup_chosen_private))).assertDoesNotExist()
    }

    @Test
    fun `a transferred repository is chosen again from there, and from the list, its new owner named before`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        for (again in listOf<() -> Unit>(
            { press("${repo.fullName} 계속 쓰기") },
            {
                press(R.string.backup_change)
                press(repo.fullName)
            },
        )) {
            if (model.connected.value !is Connection.Connected) approved()
            repo.owner = gitHub.account()
            press(R.string.backup_look)
            reads("다른 계정(${repo.owner.login})으로")
            again()
            assertEquals(repo.owner.id, model.connected.value?.chosen?.repository?.ownerId)
            reads(R.string.backup_chosen_private)
        }
    }

    @Test
    fun `with no repository but the one chosen it says that there is no other, and what can be done`() {
        gitHub.install(gitHub.repo())
        approved()
        press(R.string.backup_change)

        reads(R.string.backup_none_other)
        find(text(R.string.backup_make_press)).assertIsEnabled()
        find(text(R.string.backup_more)).assertIsEnabled()
        compose.onNode(hasText(text(R.string.backup_none_seen))).assertDoesNotExist()
    }

    @Test
    fun `where none of those seen can be used it says so`() {
        gitHub.install(gitHub.repo().apply { visibility = "public" }, gitHub.repo().apply { archived = true })
        approved()

        reads(R.string.backup_seen_unfit)
        compose.onNode(hasText(text(R.string.backup_seen))).assertDoesNotExist()
    }

    @Test
    fun `a part GitHub did not show is told of, and not that there is none`() {
        gitHub.install()
        val own = gitHub.installations.single().id
        gitHub.instead = { if ("/$own/" in it.url.text) FakeGitHub.answer(403, FakeGitHub.message("no")) else null }
        approved()

        reads(R.string.backup_unread)
        compose.onNode(hasText(text(R.string.backup_none_seen))).assertDoesNotExist()
    }

    @Test
    fun `before connecting no answer of GitHub's is waited for`() {
        val waits = BackupModel(rig.process(), CoroutineScope(StandardTestDispatcher()))
        compose.setContent { BackupScreen(waits, {}) }

        reads(R.string.backup_reading)
        compose.onNode(hasText(text(R.string.backup_busy))).assertDoesNotExist()
    }

    @Test
    fun `where the browser does not come back by itself the ways on show after a moment`() {
        show()
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { model.connect() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasText(text(R.string.backup_under_way)))
        compose.onNode(hasText("GitHub 다시 열기")).assertDoesNotExist()
        val first = browser()!!.dataString!!

        compose.mainClock.advanceTimeBy(5_000)
        compose.mainClock.autoAdvance = true
        press("GitHub 다시 열기")
        val second = browser()!!.dataString!!
        compose.runOnIdle { model.returned(gitHub.approve(GitHubUrl.of(first)!!)) }
        reads(R.string.backup_said_not_this_one)
        press("취소")
        compose.runOnIdle { model.returned(gitHub.approve(GitHubUrl.of(second)!!)) }

        assertEquals(Connection.None, model.connected.value)
        assertEquals(emptyList<String>(), gitHub.asked)
        find(text(R.string.backup_connect)).assertIsEnabled()
    }

    @Test
    fun `while GitHub is asked for what an approval gives, the screen says that and not how to connect`() {
        gitHub.install(gitHub.repo())
        val turns = StandardTestDispatcher()
        val waits = BackupModel(rig.process(), CoroutineScope(turns))
        compose.setContent { BackupScreen(waits, {}) }
        turns.scheduler.advanceUntilIdle()
        compose.runOnIdle { waits.connect() }
        turns.scheduler.advanceUntilIdle()
        val page = GitHubUrl.of(compose.runOnIdle { browser()!! }.dataString!!)!!
        var checked = false
        gitHub.instead = { ask ->
            if (ask.url.text.endsWith("/access_token")) {
                reads(R.string.backup_approving)
                compose.onNode(hasText(text(R.string.backup_connect))).assertDoesNotExist()
                checked = true
            }
            null
        }

        waits.returned(gitHub.approve(page))
        turns.scheduler.advanceUntilIdle()

        assertTrue(checked)
        compose.onNode(hasText(text(R.string.backup_approving))).assertDoesNotExist()
    }

    @Test
    fun `an approval that was not kept says so, and the way to end it at GitHub where that was not told`() {
        show()
        press(R.string.backup_connect)
        val page = GitHubUrl.of(browser()!!.dataString!!)!!
        gitHub.onTheWayBack = { File(folder.root, "connection.partial").mkdirs() }
        gitHub.instead = { if (it.url.text.endsWith("/credentials/revoke")) throw GitHubTrouble.Offline() else null }
        compose.runOnIdle { model.returned(gitHub.approve(page)) }

        reads("새로 받은 승인을 이 휴대폰에 저장하지 못해")
        reads("2027-07-05 12:00까지")
        press(R.string.backup_valid_open)
        assertEquals("https://github.com/settings/apps/authorizations", browser()?.dataString)
    }

    @Test
    fun `changing says that the one before stays as it is`() {
        val repos = List(2) { gitHub.repo() }
        gitHub.install(*repos.toTypedArray())
        approved()
        compose.runOnIdle { model.choose((model.state.value as BackupState.Choosing.Listed).reach.repositories.first()) }
        val first = model.connected.value!!.chosen!!.repository
        press(R.string.backup_change)

        reads("지우거나 바꾸지 않고 그대로 둡니다")
        reads("처음부터 다시")
        press(R.string.backup_change_not)
        reads(first.name)
    }

    @Test
    fun `disconnecting is asked once more, and without a network says until when GitHub takes the approval`() {
        gitHub.install(gitHub.repo())
        approved()
        press(R.string.backup_end)
        compose.onNode(hasText(text(R.string.backup_end_not))).performClick()
        assertTrue(model.connected.value is Connection.Connected)

        gitHub.instead = { throw GitHubTrouble.Offline() }
        press(R.string.backup_end)
        compose.onNode(hasText(text(R.string.backup_end_press))).performClick()

        assertEquals(Connection.None, model.connected.value)
        // 2027-01-02 12:00 in Seoul, and 8 hours and 184 days later.
        reads("2027-01-02 20:00까지")
        reads("2027-07-05 12:00까지")
        press(R.string.backup_valid_open)
        assertEquals("https://github.com/settings/apps/authorizations", browser()?.dataString)
    }

    @Test
    fun `a connection that ended is made again with one press`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approved()
        gitHub.revokeAll()
        press(R.string.backup_look)

        reads(R.string.backup_trouble_ended)
        reads(repo.fullName)
        press(R.string.backup_renew_press)
        assertEquals("github.com", browser()?.data?.host)
    }

    @Test
    fun `every part is under a heading, what changes is read out, and no two touch areas meet`() {
        gitHub.install(gitHub.repo(), gitHub.repo(files = arrayOf("a.md")))
        approved()

        for (title in listOf(R.string.backup_title, R.string.backup_choose, R.string.backup_make)) find(hasText(text(title)) and isHeading())
        find(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasText(text(R.string.backup_back)))
        compose.assertTouchAreasApart()
    }

    @Test
    fun `Tab reaches everything that can be pressed, in the folded phone with the largest letters too`() {
        RuntimeEnvironment.setQualifiers("w411dp-h960dp")
        RuntimeEnvironment.setFontScale(2f)
        val notes = gitHub.repo("notes")
        val open = gitHub.repo("open").apply { visibility = "public" }
        gitHub.install(notes, open)
        approved()
        compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(hasText(text(R.string.backup_back)))

        val reached = mutableSetOf<String>()
        repeat(30) {
            compose.onRoot().performKeyInput { pressKey(Key.Tab) }
            compose.waitForIdle()
            compose.onAllNodes(isFocused()).fetchSemanticsNodes().forEach { node ->
                reached += node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text }
            }
        }

        val pressed = listOf(R.string.backup_search, R.string.backup_make_name, R.string.backup_more, R.string.backup_make_press, R.string.backup_look, R.string.backup_end, R.string.backup_back).map(::text)
        for (each in pressed + notes.fullName) assertTrue("$each of $reached", reached.any { each in it })
        assertFalse("nothing to press there", reached.any { open.fullName in it })
    }

    @Test
    fun `one that the app made is called private at once, without another press`() {
        gitHub.install()
        approved()
        press(R.string.backup_make_press)
        gitHub.asked.clear()

        reads(R.string.backup_chosen_private)
        reads(R.string.backup_chosen_made)
        assertFalse(shows(R.string.backup_standing_asked) || shows(R.string.backup_busy))
        assertEquals("nothing is being asked", emptyList<String>(), gitHub.asked)
    }

    /** What GitHub said of the repository before is not said of the one made in its place. */
    @Test
    fun `a new one in place of one that became public, or was given away, is not called that`() {
        val repo = gitHub.repo("notes")
        gitHub.install(repo)
        approved()
        for ((change, words) in listOf<Pair<() -> Unit, String>>(
            { repo.visibility = "public" } to text(R.string.backup_unfit_public),
            {
                val of = gitHub.own.last { it.name != "notes" }
                of.owner = gitHub.account()
            } to "으로 옮겨졌습니다",
        )) {
            change()
            press(R.string.backup_look)
            reads(words)
            press(R.string.backup_change)
            press(R.string.backup_make_press)

            assertTrue(model.connected.value?.chosen?.repository?.name.orEmpty().endsWith("/campuslife-backup"))
            reads(R.string.backup_chosen_private)
            assertFalse(words, shows(words))
        }
    }

    @Test
    fun `the name that is offered is one the account does not have, and the one it has is not asked for`() {
        gitHub.install()
        approved()
        press(R.string.backup_make_press)
        press(R.string.backup_change)
        find(hasText("campuslife-backup-2"))
        gitHub.asked.clear()

        compose.onNodeWithTag(BACKUP_NAME).performTextReplacement("campuslife-backup")
        press(R.string.backup_make_press)

        reads(R.string.backup_said_name_taken)
        find(hasText("campuslife-backup-2"))
        assertEquals(emptyList<String>(), gitHub.asked)
        assertEquals(1, gitHub.own.size)
    }

    @Test
    fun `one that was there before the press is not said to have come of it`() {
        gitHub.install()
        approved()
        press(R.string.backup_make_press)
        press(R.string.backup_change)
        gitHub.instead = { throw GitHubTrouble.Offline() }
        press(R.string.backup_make_press)
        reads("저장소 ‘campuslife-backup-2’: GitHub의 답을 받지 못해")
        gitHub.instead = { null }
        press(R.string.backup_look)

        assertFalse(shows(R.string.backup_said_made_before) || shows("답을 받지 못해"))
        reads(R.string.backup_none_other)
        assertEquals(1, gitHub.own.size)
    }

    @Test
    fun `a transferred repository that holds other things is kept with the one press that says so`() {
        val repo = gitHub.repo("notes", files = arrayOf("diary.md"))
        gitHub.install(repo)
        approved()
        press(R.string.backup_other_use)
        repo.owner = gitHub.account()
        press(R.string.backup_look)

        press("${repo.fullName} 계속 쓰기")

        assertEquals(repo.owner.id, model.connected.value?.chosen?.repository?.ownerId)
        reads(R.string.backup_chosen_private)
        assertFalse(shows("계속 쓰기"))
    }

    @Test
    fun `where the phone could not store what GitHub said, nothing is said to be under way`() {
        val repo = gitHub.repo("notes")
        gitHub.install(repo)
        approved()
        repo.name = "renamed"
        File(folder.root, "connection.partial").mkdirs()
        press(R.string.backup_look)

        reads(R.string.backup_said_not_stored)
        reads(R.string.backup_standing_not_told)
        assertFalse(shows(R.string.backup_standing_asked) || shows(R.string.backup_busy))
        find(text(R.string.backup_look)).assertIsEnabled()
    }

    private fun show() {
        compose.setContent { BackupScreen(model, {}) }
        compose.waitForIdle()
    }

    private fun approved() {
        show()
        press(R.string.backup_connect)
        val page = GitHubUrl.of(browser()!!.dataString!!)!!
        compose.runOnIdle { model.returned(gitHub.approve(page)) }
        compose.waitForIdle()
        assertNull("no page opens by itself", browser())
    }

    private fun browser(): Intent? = shadowOf(context).nextStartedActivity

    private fun find(matcher: SemanticsMatcher) = compose.onNodeWithTag(BACKUP_LIST).performScrollToNode(matcher).let { compose.onAllNodes(matcher)[0] }

    private fun find(words: String) = find(hasText(words, substring = true))

    /** Whether the words are anywhere on the screen, also where they are to be scrolled to. */
    private fun shows(words: String): Boolean = runCatching { find(words) }.isSuccess

    private fun shows(id: Int): Boolean = shows(text(id))

    private fun reads(words: String) {
        find(words).assertIsDisplayed()
    }

    private fun reads(id: Int) = reads(text(id))

    private fun press(id: Int) = press(text(id))

    private fun press(words: String) {
        find(hasText(words) and hasClickAction()).performClick()
        compose.waitForIdle()
    }

    private fun text(id: Int): String = context.getString(id)
}
