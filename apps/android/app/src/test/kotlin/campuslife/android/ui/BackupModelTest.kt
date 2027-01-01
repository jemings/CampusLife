package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Connection
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubHttp
import campuslife.android.github.GitHubRig
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.Repositories
import campuslife.android.github.Unfit
import campuslife.android.github.Unhurried
import campuslife.android.github.chosen
import campuslife.android.ui.BackupModel.Said
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** What the user presses on "데이터 백업", and what comes of it. */
@RunWith(AndroidJUnit4::class)
class BackupModelTest {
    private val clock = TestClock { Instant.parse("2027-01-02T03:00:00Z") }
    private var elapsed = 0L

    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val gitHub = FakeGitHub(clock)

    private val rig by lazy { GitHubRig(gitHub, File(folder.root, "connection"), clock) }
    private val model by lazy { process() }
    private val state get() = model.state.value
    private val chosen get() = model.connected.value?.chosen?.repository

    /** The app as it starts anew on what is on the disk. */
    private fun process(http: GitHubHttp = Unhurried(gitHub) { elapsed }): BackupModel {
        val connection = rig.process(http)
        return BackupModel(connection, Repositories(connection), CoroutineScope(Dispatchers.Unconfined))
    }

    private fun pageOf(model: BackupModel): GitHubUrl = model.state.value.open!!.also { model.opened() }

    private fun approve() {
        model.connect()
        model.returned(gitHub.approve(pageOf(model)))
    }

    @Test
    fun `looking asks GitHub nothing before the user connects`() {
        repeat(3) { model.look() }

        assertEquals(Connection.None, model.connected.value)
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    /** The fewest steps (#312): one press, GitHub's own pages, and the repository is chosen. */
    @Test
    fun `a first connection is one press in the app, with GitHub's two pages one after the other`() {
        val repo = gitHub.repo()
        approve()

        assertEquals("the page that installs the app opens by itself", GitHubConnection.INSTALL, pageOf(model))
        assertNull(state.said)
        model.returned(gitHub.install(repo))

        assertEquals(repo.id, chosen?.id)
        assertEquals(repo.fullName, chosen?.name)
        assertNull(state.open)
        assertFalse(state.busy)
    }

    @Test
    fun `where the app is installed already, one press and one page do`() {
        val repo = gitHub.repo()
        gitHub.install(repo)

        approve()

        assertEquals(repo.id, chosen?.id)
        assertNull(state.open)
    }

    @Test
    fun `the process may die at GitHub's pages, both times`() {
        val repo = gitHub.repo()
        model.connect()
        val first = gitHub.approve(pageOf(model))

        val second = process().also { it.returned(first) }
        assertEquals(GitHubConnection.INSTALL, pageOf(second))
        val after = gitHub.install(repo)

        val third = process().also { it.returned(after) }
        assertEquals(repo.id, third.connected.value?.chosen?.repository?.id)
        assertTrue(third.state.value.arrived)
    }

    @Test
    fun `a user who comes back from installing without the redirect is seen as the screen shows`() {
        approve()
        pageOf(model)
        gitHub.install(gitHub.repo())

        model.look()

        assertEquals(gitHub.installations.single().repositories.single().id, chosen?.id)
    }

    @Test
    fun `the page that installs the app opens by itself once, not each time the user comes back without it`() {
        approve()
        pageOf(model)

        repeat(3) { model.look() }

        assertNull(state.open)
        assertEquals(false, state.reach?.installed)
    }

    @Test
    fun `of several the user chooses`() {
        val repos = List(3) { gitHub.repo() }
        gitHub.install(*repos.toTypedArray())
        approve()
        assertNull(chosen)

        model.choose(state.reach!!.repositories.single { it.id == repos[1].id })

        assertEquals(repos[1].id, chosen?.id)
    }

    @Test
    fun `the only one is not chosen by itself when the app sees every repository, or it cannot be used`() {
        val repo = gitHub.repo()
        gitHub.install(repo, all = true)
        approve()
        assertNull(chosen)

        gitHub.installations.single().all = false
        repo.visibility = "public"
        model.look()
        assertNull(chosen)
        assertEquals(Unfit.PUBLIC, state.reach!!.repositories.single().unfit)
    }

    @Test
    fun `the only one that holds other things is asked about, and a new one can be made instead`() {
        val repo = gitHub.repo(files = arrayOf("diary.md"))
        gitHub.install(repo)
        approve()
        assertEquals(repo.id, state.asks?.id)
        assertNull(chosen)

        // Coming back to the screen neither asks again nor chooses.
        model.look()
        assertEquals(repo.id, state.asks?.id)

        model.make()
        assertEquals("campuslife-backup", chosen?.name?.substringAfter("/"))
        assertEquals(true, chosen?.made)
        assertNull(state.asks)
    }

    @Test
    fun `the one that holds other things is used when the user says so`() {
        val repo = gitHub.repo(files = arrayOf("diary.md"))
        gitHub.install(repo)
        approve()

        model.chooseEvenSo()

        assertEquals(repo.id, chosen?.id)
    }

    @Test
    fun `one that holds a backup is said to`() {
        gitHub.install(gitHub.repo(files = arrayOf("campuslife/backup.json")))
        approve()

        assertEquals(Said.Done.HOLDS_BACKUP, state.said)
    }

    @Test
    fun `a name that is taken is offered with the next number`() {
        gitHub.install()
        gitHub.taken += listOf("campuslife-backup", "campuslife-backup-2")
        approve()

        model.make()
        assertEquals(Said.Done.NAME_TAKEN to "campuslife-backup-2", state.said to state.name)
        model.make()
        assertEquals("campuslife-backup-3", state.name)
        model.make()
        assertEquals("campuslife-backup-3", chosen?.name?.substringAfter("/"))

        assertEquals("x-10", BackupModel.nextName("x-9"))
        assertEquals("x-1-2", BackupModel.nextName("x-1"))
    }

    @Test
    fun `a name GitHub would change is not sent`() {
        gitHub.install()
        approve()
        gitHub.asked.clear()
        model.rename("내 백업")

        model.make()

        assertEquals(Said.Done.NAME_REFUSED, state.said)
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    /** The screen comes to the front with the browser's answer, and may look only after that has failed. */
    @Test
    fun `an approval that got no answer is still told of as the screen shows`() {
        model.connect()
        val address = gitHub.approve(pageOf(model))
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.returned(address)
        gitHub.instead = { null }

        model.look()

        assertTrue((state.said as Said.Trouble).why is GitHubTrouble.Offline)
        assertEquals(Connection.None, model.connected.value)
    }

    /** A second try would make a second repository. */
    @Test
    fun `a repository whose making was not answered is looked for, and not made again`() {
        gitHub.install()
        approve()
        gitHub.onTheWayBack = { if (it.method == "POST") throw GitHubTrouble.Slow() }

        model.make()

        assertEquals(Said.Done.MAYBE_MADE, state.said)
        assertEquals(1, state.reach?.repositories?.size)
        assertEquals(1, gitHub.asked.count { it == "POST /user/repos" })
    }

    @Test
    fun `changing keeps the one chosen until another is, and touches neither`() {
        val (first, second) = List(2) { gitHub.repo() }
        gitHub.install(first, second)
        approve()
        model.choose(state.reach!!.repositories.single { it.id == first.id })

        model.change()
        assertEquals(first.id, chosen?.id)
        model.changeNot()
        assertFalse(state.changing)

        model.change()
        model.choose(state.reach!!.repositories.single { it.id == second.id })
        assertEquals(second.id, chosen?.id)
        assertFalse(state.changing)
        assertTrue(gitHub.asked.none { it.startsWith("PUT") || it.startsWith("PATCH") || it.startsWith("DELETE") || it == "POST /user/repos" })
    }

    @Test
    fun `a chosen repository that is made public is said so as the screen shows, and is fit again once it is private`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approve()

        repo.visibility = "public"
        model.look()
        assertEquals(Unfit.PUBLIC, state.unfit)

        repo.visibility = "private"
        model.look()
        assertNull(state.unfit)
    }

    @Test
    fun `disconnecting says what became of the approval`() {
        gitHub.install(gitHub.repo())
        approve()
        model.disconnect()
        assertEquals(Said.Done.DISCONNECTED, state.said)
        assertEquals(Connection.None, model.connected.value)

        approve()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.disconnect()
        val start = clock.instant().toEpochMilli()
        assertEquals(Said.StillValid(Left.Valid(start + 28_800_000, start + 15_897_600_000)), state.said)
        assertEquals(Connection.None, model.connected.value)
    }

    @Test
    fun `an approval that ended elsewhere says to connect again, and keeps the repository`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approve()
        gitHub.revokeAll()

        model.look()
        assertTrue(model.connected.value is Connection.MustRenew)
        approve()

        assertEquals(repo.id, chosen?.id)
        assertNull(state.said)
    }

    @Test
    fun `what came back for no attempt of ours says so only while one is waited for`() {
        model.returned("campuslife://github?code=abc&state=def")
        assertNull(state.said)

        model.connect()
        model.returned("campuslife://github?code=abc&state=def")
        assertEquals(Said.Done.NOT_THIS_ONE, state.said)
        assertTrue(model.connected.value is Connection.UnderWay)
    }

    /** The press was on its way as the approval came. */
    @Test
    fun `connecting once more over an approval that holds does nothing`() {
        gitHub.install(gitHub.repo())
        approve()

        model.connect()

        assertNull(state.open)
        assertTrue(model.connected.value is Connection.Connected)
    }

    @Test
    fun `each trouble ends what was done, asks nothing more by itself, and the next press goes on`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        for (trouble in listOf(GitHubTrouble.Offline(), GitHubTrouble.Slow(), GitHubTrouble.NotTrusted())) {
            gitHub.asked.clear()
            gitHub.instead = { throw trouble }
            model.look()
            assertEquals(Said.Trouble(trouble), state.said)
            assertFalse(state.busy)
            assertEquals(1, gitHub.asked.size)
        }
        for ((status, trouble) in listOf(403 to GitHubTrouble.Forbidden::class, 404 to GitHubTrouble.Missing::class, 422 to GitHubTrouble.Invalid::class, 503 to GitHubTrouble.Down::class)) {
            gitHub.asked.clear()
            gitHub.instead = { FakeGitHub.answer(status, FakeGitHub.message("no")) }
            model.look()
            assertEquals(trouble, (state.said as Said.Trouble).why::class)
            assertEquals(1, gitHub.asked.size)
        }
        gitHub.instead = { null }

        model.look()
        assertNull("what went wrong is over", state.said)
        model.choose(state.reach!!.repositories.first())
        assertTrue(model.connected.value is Connection.Connected)
    }

    @Test
    fun `however often the user presses, a limit is waited out without a request`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        gitHub.instead = { FakeGitHub.answer(403, FakeGitHub.message("limit"), "retry-after" to "120") }
        model.look()
        gitHub.instead = { null }
        gitHub.asked.clear()

        repeat(10) { model.look() }
        assertEquals(emptyList<String>(), gitHub.asked)
        assertTrue((state.said as Said.Trouble).why is GitHubTrouble.Limited)

        elapsed += 120_000
        model.look()
        assertTrue(gitHub.asked.isNotEmpty())
    }

    @Test
    fun `a phone that cannot store says so, and keeps what there was`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        File(folder.root, "connection.partial").mkdirs()

        model.choose(state.reach!!.repositories.first())

        assertEquals(Said.Done.NOT_STORED, state.said)
        assertTrue(model.connected.value is Connection.Unchosen)
    }
}
