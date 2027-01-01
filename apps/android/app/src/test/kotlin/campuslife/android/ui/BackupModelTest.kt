package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Connection
import campuslife.android.github.ConnectionFile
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
import campuslife.android.ui.BackupModel.Standing
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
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

        assertEquals(Said.Done.MADE_AFTER_ALL, state.said)
        assertEquals(1, state.reach?.repositories?.size)
        assertEquals(1, gitHub.asked.count { it == "POST /user/repos" })
    }

    /** The network goes as the repository is made, and stays away for the list that is asked for next. */
    private fun makeWithoutAnswer(name: String = "campuslife-backup") {
        gitHub.install()
        approve()
        model.rename(name)
        gitHub.onTheWayBack = {
            if (it.method == "POST") {
                gitHub.instead = { throw GitHubTrouble.Offline() }
                throw GitHubTrouble.Offline()
            }
        }
        model.make()
        gitHub.onTheWayBack = {}
    }

    private val made get() = gitHub.installations.single().repositories

    @Test
    fun `while it is not known whether a repository was made, no press makes a second one`() {
        makeWithoutAnswer()
        assertEquals(Said.Done.MAYBE_MADE, state.said)
        model.rename("another-name")
        model.make()
        assertEquals("still not known", Said.Done.MAYBE_MADE, state.said)

        gitHub.instead = { null }
        model.make()

        assertEquals(Said.Done.MADE_AFTER_ALL, state.said)
        assertEquals(listOf("campuslife-backup"), made.map { it.name })
        // Known now: one by that name is not made again, and is not offered another name either.
        model.rename("campuslife-backup")
        model.make()
        assertEquals(Said.Done.ALREADY_THERE to "campuslife-backup", state.said to state.name)
        assertEquals(1, made.size)
    }

    @Test
    fun `one that was made and that no list shows yet is asked for by its name`() {
        makeWithoutAnswer()
        gitHub.instead = { ask -> if (ask.url.text.contains("/repositories?")) FakeGitHub.answer(200, buildJsonObject { putJsonArray("repositories") {} }) else null }

        model.make()

        assertEquals(Said.Done.MADE_AFTER_ALL, state.said)
        assertEquals(1, made.size)
    }

    @Test
    fun `asking again settles whether one was made, and says no more that it is not known`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        assertEquals(Said.Done.MAYBE_MADE, state.said)

        model.look()

        assertNull(state.said)
        assertNull(state.maybeMade)
        assertEquals(0, made.size)
    }

    /** The list shows another one alone, which is not the one the user asked for. */
    @Test
    fun `while the one that was made is in no list yet, no other is chosen by itself`() {
        makeWithoutAnswer()
        val other = gitHub.repo()
        gitHub.instead = { ask ->
            if (!ask.url.text.contains("/repositories?")) null else FakeGitHub.answer(200, buildJsonObject { putJsonArray("repositories") { add(FakeGitHub.repoJson(other)) } })
        }

        model.look()

        assertEquals(Said.Done.MADE_AFTER_ALL, state.said)
        assertTrue(model.connected.value is Connection.Unchosen)
    }

    @Test
    fun `one that was not made is made by the next press`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        assertEquals(Said.Done.MAYBE_MADE, state.said)
        gitHub.instead = { null }

        model.make()

        assertEquals("campuslife-backup" to 1, chosen?.name?.substringAfter("/") to made.size)
    }

    @Test
    fun `a process that died as the repository was made finds it before it can make one`() {
        makeWithoutAnswer()
        val next = process()
        next.look()
        next.make()
        assertEquals(emptyList<String>(), gitHub.asked.filter { it == "POST /user/repos" }.drop(1))
        gitHub.instead = { null }

        next.look()
        next.make()

        assertEquals(1, made.size)
        assertEquals(made.single().id, next.connected.value?.chosen?.repository?.id)
    }

    @Test
    fun `whatever keeps the answer of making away, it may be there`() {
        for (trouble in listOf(GitHubTrouble.Offline(), GitHubTrouble.Slow(), GitHubTrouble.NotTrusted(), GitHubTrouble.Down(502), GitHubTrouble.Strange("synthetic"))) {
            val each = BackupModelTest()
            each.folder.create()
            each.gitHub.instead = { if (it.method == "POST" && it.url.text.endsWith("/user/repos")) throw trouble else null }
            each.gitHub.install()
            each.approve()
            each.model.make()
            assertEquals(trouble.toString(), Said.Done.MAYBE_MADE, each.state.said)
            each.folder.delete()
        }
    }

    @Test
    fun `it is not fit before GitHub said so, nor after the screen left the front, nor after a failure`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approve()
        val next = process()
        val asked = mutableListOf<Standing>()
        gitHub.instead = { null.also { asked += next.state.value.standing } }
        next.look()
        assertEquals(listOf<Standing>(Standing.Unknown), asked)
        assertEquals(Standing.Fit, next.state.value.standing)

        next.unseen()
        assertEquals(Standing.Unknown, next.state.value.standing)

        // The answer to a question of before the screen left is none of how it is when it is back.
        gitHub.instead = { null.also { next.unseen() } }
        next.look()
        assertEquals(Standing.Unknown, next.state.value.standing)

        gitHub.instead = { null }
        next.look()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        next.change()
        next.changeNot()
        assertEquals(Standing.NotTold, next.state.value.standing)
    }

    @Test
    fun `the account shown is the one that approved, also when GitHub did not say at once`() {
        gitHub.install(gitHub.repo())
        approve()
        val rest = ConnectionFile(rig.file, rig.key.sealer)
        val before = rest.read() as Connection.Connected
        rest.write(before.copy(chosen = before.chosen.copy(account = "someone-before")))
        val next = process()
        gitHub.revokeAll()
        next.look()
        next.connect()
        val page = pageOf(next)
        gitHub.instead = { if (it.token != null) throw GitHubTrouble.Offline() else null }
        next.returned(gitHub.approve(page))
        assertNull(next.connected.value?.chosen?.account)

        gitHub.instead = { null }
        next.look()

        assertEquals(gitHub.user.login, next.connected.value?.chosen?.account)
    }

    @Test
    fun `an approval that was not kept is said to, and given up`() {
        model.connect()
        val page = pageOf(model)
        gitHub.onTheWayBack = { File(folder.root, "connection.partial").mkdirs() }

        model.returned(gitHub.approve(page))

        assertEquals(Left.Nothing, ((state.said as Said.Trouble).why as GitHubTrouble.NotKept).left)
        assertEquals(0, gitHub.valid)
        assertEquals(Connection.None, model.connected.value)
    }

    @Test
    fun `disconnecting after the key was lost says that the approval may still hold`() {
        gitHub.install(gitHub.repo())
        approve()
        rig.key.lose()
        val next = process()
        next.look()

        next.disconnect()

        assertEquals(Said.StillValid(Left.Valid(null, null)), next.state.value.said)
    }

    @Test
    fun `GitHub is said to be asked only while it is`() {
        val asking = mutableListOf<Boolean>()
        model.look()
        model.connect()
        val page = pageOf(model)
        assertFalse(state.asking)
        gitHub.instead = { null.also { asking += state.asking } }
        gitHub.install(gitHub.repo())

        model.returned(gitHub.approve(page))
        model.look()
        model.disconnect()

        assertTrue(asking.size > 5 && asking.all { it })
        assertFalse(state.asking || state.busy)
    }

    /** What hangs is a list of many pages, each of which may take its time. */
    @Test
    fun `disconnecting waits for nothing that is under way, and nothing of that is told any more`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        val hangs = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val connection = rig.process({ ask ->
            if (ask.url.text.contains("/installations?")) {
                begun.countDown()
                hangs.await()
            }
            gitHub.send(ask)
        })
        val slow = BackupModel(connection, Repositories(connection), CoroutineScope(Dispatchers.IO))
        slow.look()
        assertTrue(begun.await(10, TimeUnit.SECONDS))
        slow.look()

        slow.disconnect()

        val until = System.nanoTime() + 10_000_000_000
        while (slow.state.value.said == null && System.nanoTime() < until) Thread.sleep(10)
        assertEquals(Said.Done.DISCONNECTED, slow.state.value.said)
        assertEquals(Connection.None, slow.connected.value)
        hangs.countDown()
        Thread.sleep(300)
        assertEquals(BackupModel.State(said = Said.Done.DISCONNECTED), slow.state.value)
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
        assertEquals(Unfit.PUBLIC, (state.standing as Standing.Refused).why)

        repo.visibility = "private"
        model.look()
        assertEquals(Standing.Fit, state.standing)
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
