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
import campuslife.android.github.tokens
import campuslife.android.ui.BackupState.AtGitHub
import campuslife.android.ui.BackupState.Choosing
import campuslife.android.ui.BackupState.Using
import java.io.File
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import org.junit.After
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
    private var time = Instant.parse("2027-01-02T03:00:00Z")
    private var atClock: () -> Unit = {}
    private val clock = TestClock { time.also { atClock() } }
    private var elapsed = 0L

    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val gitHub = FakeGitHub(clock)

    private val rig by lazy { GitHubRig(gitHub, File(folder.root, "connection"), clock) }
    private val model by lazy { process() }
    private val state get() = model.state.value
    private val chosen get() = model.connected.value?.chosen?.repository

    /** The repositories to choose from, as the screen has them. */
    private val listed get() = state as Choosing.Listed

    /** The app as it starts anew on what is on the disk. */
    private fun process(dispatcher: CoroutineDispatcher = Dispatchers.Unconfined, http: GitHubHttp = Unhurried(gitHub) { elapsed }) =
        BackupModel(rig.process(http), CoroutineScope(dispatcher + CoroutineExceptionHandler { _, failure -> crashes += failure }))

    /** What would have ended the app. */
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())

    @After
    fun nothingCrashed() = assertEquals(emptyList<Throwable>(), crashes)

    private fun pageOf(model: BackupModel): GitHubUrl = model.state.value.page!!.also { model.opened() }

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
        assertEquals("nothing more to press", Using.Fit(model.connected.value!!.chosen!!, null), state)
    }

    @Test
    fun `where the app is installed already, one press and one page do`() {
        val repo = gitHub.repo()
        gitHub.install(repo)

        approve()

        assertEquals(repo.id, chosen?.id)
        assertEquals(Using.Fit(model.connected.value!!.chosen!!, null), state)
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
        assertTrue(third.arrived.value)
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

        assertEquals(Choosing.Uninstalled(gitHub.user.login, null, null, page = null), state)
    }

    @Test
    fun `of several the user chooses`() {
        val repos = List(3) { gitHub.repo() }
        gitHub.install(*repos.toTypedArray())
        approve()
        assertNull(chosen)

        model.choose(listed.reach.repositories.single { it.id == repos[1].id })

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
        assertEquals(Unfit.PUBLIC, listed.reach.repositories.single().unfit)
    }

    @Test
    fun `one that became public after it was listed is not chosen, and it is said why`() {
        val repos = List(2) { gitHub.repo() }
        gitHub.install(*repos.toTypedArray())
        approve()
        repos[0].visibility = "public"

        model.choose(listed.reach.repositories.single { it.id == repos[0].id })

        assertEquals(Said.Refused(repos[0].fullName, Unfit.PUBLIC), state.said)
        assertNull(chosen)
    }

    @Test
    fun `the only one that holds other things is asked about, and a new one can be made instead`() {
        val repo = gitHub.repo(files = arrayOf("diary.md"))
        gitHub.install(repo)
        approve()
        assertEquals(repo.id, listed.question?.id)
        assertNull(chosen)

        // Coming back to the screen neither asks again nor chooses.
        model.look()
        assertEquals(repo.id, listed.question?.id)

        model.make()
        assertEquals("campuslife-backup", chosen?.name?.substringAfter("/"))
        assertEquals(true, chosen?.made)
        assertEquals("GitHub said so as it was made", Using.Fit(model.connected.value!!.chosen!!, null), state)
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

        assertEquals(Note.HOLDS_BACKUP, (state as Using.Fit).note)
    }

    @Test
    fun `a name that is taken is offered with the next number`() {
        gitHub.install()
        gitHub.taken += listOf("campuslife-backup", "campuslife-backup-2")
        approve()

        model.make()
        assertEquals(NewName.Fault.TAKEN to "campuslife-backup-2", listed.name.fault to listed.offered)
        model.make()
        assertEquals("campuslife-backup-3", listed.offered)
        model.make()
        assertEquals("campuslife-backup-3", chosen?.name?.substringAfter("/"))

        assertEquals("x-10", Repositories.nextName("x-9"))
        assertEquals("x-1-2", Repositories.nextName("x-1"))
    }

    @Test
    fun `a name GitHub would change is not sent`() {
        gitHub.install()
        approve()
        gitHub.asked.clear()
        model.rename("내 백업")

        model.make()

        assertEquals(NewName.Fault.REFUSED to "내 백업", listed.name.fault to listed.offered)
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
        assertEquals("the approval may be there", BackupState.MustRenew(null, state.said as Said.Trouble), state)
        assertEquals(Connection.MustRenew(null, loose = true), model.connected.value)
    }

    /** A second try would make a second repository. */
    @Test
    fun `a repository whose making was not answered is looked for, and not made again`() {
        gitHub.install()
        approve()
        gitHub.onTheWayBack = { if (it.method == "POST") throw GitHubTrouble.Slow() }

        model.make()

        assertEquals(made.single().id, chosen?.id)
        assertEquals("as if the answer had come", Using.Fit(model.connected.value!!.chosen!!, null), state)
        assertEquals(1, gitHub.asked.count { it == "POST /user/repos" })
    }

    /** The network goes as the repository is made, and stays away. */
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

    private val made get() = gitHub.own

    @Test
    fun `while it is not known whether a repository was made, no press makes a second one`() {
        makeWithoutAnswer()
        assertEquals(Said.MaybeMade("campuslife-backup"), state.said)
        model.rename("another-name")
        model.make()
        assertEquals("still not known", Said.MaybeMade("campuslife-backup"), state.said)

        gitHub.instead = { null }
        model.make()

        assertEquals(made.single().id, chosen?.id)
        assertEquals(Note.MADE_BEFORE, (state as Using.Fit).note)
        assertEquals(listOf("campuslife-backup"), made.map { it.name })
        // Known now: one by that name is not asked for again.
        model.change()
        model.rename("campuslife-backup")
        gitHub.asked.clear()
        model.make()
        assertEquals(NewName.Fault.TAKEN to "campuslife-backup-2", listed.name.fault to listed.offered)
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `one that was made and that no list shows yet is asked for by its name`() {
        makeWithoutAnswer()
        gitHub.instead = { ask -> if (ask.url.text.contains("/repositories?")) FakeGitHub.answer(200, buildJsonObject { putJsonArray("repositories") {} }) else null }

        model.make()

        assertEquals(made.single().id, chosen?.id)
    }

    @Test
    fun `asking again settles whether one was made, and says no more that it is not known`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST" || "/repos/" in it.url.text) throw GitHubTrouble.Offline() else null }
        model.make()
        assertEquals(Said.MaybeMade("campuslife-backup"), state.said)
        gitHub.instead = { null }

        model.look()

        assertNull(state.said)
        assertEquals("campuslife-backup", listed.offered)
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

        assertEquals(made.single().id, chosen?.id)
    }

    @Test
    fun `nor is one chosen by itself while the one that was asked for is not there`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        gitHub.instead = { null }
        val other = gitHub.repo().also { gitHub.installations.single().repositories += it }

        model.look()

        assertEquals(listOf(other.id) to null, listed.reach.repositories.map { it.id } to chosen)
        model.make()
        assertEquals("campuslife-backup", chosen?.name?.substringAfter("/"))
    }

    @Test
    fun `one that was not made is made by the next press`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        assertTrue("nothing was made, and why", (state.said as Said.Trouble).why is GitHubTrouble.Offline)
        gitHub.instead = { null }

        model.make()

        assertEquals("campuslife-backup" to 1, chosen?.name?.substringAfter("/") to made.size)
    }

    @Test
    fun `a process that died as the repository was made finds it before it can make one`() {
        makeWithoutAnswer("my-copy")
        val next = process()
        next.look()
        next.make()
        assertEquals(emptyList<String>(), gitHub.asked.filter { it == "POST /user/repos" }.drop(1))
        gitHub.instead = { null }

        next.look()
        next.make()

        assertEquals(1, made.size)
        assertEquals(made.single().id, next.connected.value?.chosen?.repository?.id)
        assertEquals(Note.MADE_BEFORE, (next.state.value as Using.Fit).note)
    }

    @Test
    fun `whatever keeps the answer of making away, it may be there`() {
        for (trouble in listOf(GitHubTrouble.Offline(), GitHubTrouble.Slow(), GitHubTrouble.NotTrusted(), GitHubTrouble.Down(502), GitHubTrouble.Strange("synthetic"))) {
            val each = BackupModelTest()
            each.folder.create()
            each.gitHub.instead = { if (it.method == "POST" && it.url.text.endsWith("/user/repos") || "/repos/" in it.url.text) throw trouble else null }
            each.gitHub.install()
            each.approve()
            each.model.make()
            assertEquals(trouble.toString(), Said.MaybeMade("campuslife-backup"), each.state.said)
            each.folder.delete()
        }
    }

    /** The user typed on while GitHub was asked. */
    @Test
    fun `a name that is taken does not put another over what the user types`() {
        gitHub.install()
        gitHub.taken += "mine"
        approve()
        model.rename("mine")
        gitHub.instead = { null.also { _ -> if (it.method == "POST") model.rename("my-own") } }

        model.make()

        assertEquals("my-own", listed.offered)
    }

    @Test
    fun `another repository of that name is said to be one, and the next name is made`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST" || "/repos/" in it.url.text) throw GitHubTrouble.Offline() else null }
        model.make()
        val theirs = gitHub.repo("campuslife-backup").apply { visibility = "public" }
        gitHub.instead = { if (it.url.text.endsWith("/repos/${gitHub.user.login}/campuslife-backup")) FakeGitHub.answer(200, FakeGitHub.repoJson(theirs)) else null }

        model.look()

        assertEquals(NewName.Fault.TAKEN to "campuslife-backup-2", listed.name.fault to listed.offered)
        assertNull(chosen)
        model.make()
        assertEquals("campuslife-backup-2", chosen?.name?.substringAfter("/"))
    }

    @Test
    fun `one that GitHub has and does not show is said to be that, and taken once it shows`() {
        gitHub.install()
        approve()
        gitHub.onTheWayBack = { if (it.method == "POST") throw GitHubTrouble.Slow() }
        gitHub.instead = { if ("/repos/" in it.url.text) FakeGitHub.answer(404, FakeGitHub.message("Not Found")) else if ("/repositories?" in it.url.text) NOTHING else null }
        model.make()
        gitHub.onTheWayBack = {}
        model.make()
        assertEquals(Said.Hidden("campuslife-backup"), state.said)
        gitHub.instead = { null }

        model.look()

        assertEquals(made.single().id, chosen?.id)
    }

    @Test
    fun `a wish of another account's is not looked for under the one that approves now`() {
        gitHub.install(gitHub.repo())
        approve()
        model.change()
        gitHub.instead = { if (it.method == "POST" || "/repos/" in it.url.text) throw GitHubTrouble.Offline() else null }
        model.make()
        gitHub.instead = { null }
        gitHub.revokeAll()
        model.look()
        gitHub.user = gitHub.account()
        gitHub.installations.clear()
        gitHub.install(gitHub.repo("campuslife-backup"))
        gitHub.asked.clear()

        approve()
        model.change()

        assertTrue(gitHub.asked.none { it.startsWith("GET /repos/") })
        assertTrue(state.toString(), (state as Choosing).news == null)
    }

    @Test
    fun `it is not fit before GitHub said so, nor after the screen left the front, nor after a failure`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approve()
        val next = process()
        val asked = mutableListOf<BackupState>()
        gitHub.instead = { null.also { asked += next.state.value } }
        next.look()
        val held = next.connected.value!!.chosen!!
        assertEquals(listOf<BackupState>(Using.Asked(held, null)), asked)
        assertEquals(Using.Fit(held, null), next.state.value)

        next.unseen()
        assertEquals(Using.Unknown(held, null, null), next.state.value)

        // The answer to a question of before the screen left is none of how it is when it is back.
        gitHub.instead = { null.also { next.unseen() } }
        next.look()
        assertEquals(Using.Unknown(held, null, null), next.state.value)

        gitHub.instead = { null }
        next.look()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        next.change()
        next.changeNot()
        assertEquals(Using.Unknown(held, null, null), next.state.value)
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

        assertEquals(Left.Nothing, (((state as BackupState.Unconnected).said as Said.Trouble).why as GitHubTrouble.NotKept).left)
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
        assertFalse(state.asks)
        gitHub.instead = { null.also { asking += state.asks } }
        gitHub.install(gitHub.repo())

        model.returned(gitHub.approve(page))
        model.look()
        model.disconnect()

        assertTrue(asking.size > 5 && asking.all { it })
        assertFalse(state.asks)
    }

    /** What hangs is a list of many pages, each of which may take its time. */
    @Test
    fun `disconnecting waits for nothing that is under way, and nothing of that is told any more`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        val hangs = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val slow = process(Dispatchers.IO) { ask ->
            if (ask.url.text.contains("/installations?") && begun.count == 1L) {
                begun.countDown()
                hangs.await()
            }
            gitHub.send(ask)
        }
        slow.look()
        assertTrue(begun.await(10, TimeUnit.SECONDS))
        slow.look()

        slow.disconnect()

        await { slow.state.value == BackupState.Unconnected(Said.Disconnected) }
        assertEquals(Connection.None, slow.connected.value)
        // Nor does the connection that is made next wait for it, or hear of it.
        slow.connect()
        await { slow.state.value.page != null }
        slow.returned(gitHub.approve(pageOf(slow)))
        await { slow.state.value is Choosing.Listed && !slow.state.value.asks }
        val since = slow.state.value
        hangs.countDown()
        Thread.sleep(300)
        assertEquals(since, slow.state.value)
        assertEquals(1, gitHub.valid)
    }

    @Test
    fun `while GitHub is told of the end the screen says that, whatever the user does`() {
        gitHub.install(gitHub.repo())
        approve()
        val during = mutableListOf<BackupState>()
        gitHub.instead = {
            null.also {
                for (step in listOf(model::unseen, model::look, model::connect, model::change, model::make, model::cancel)) {
                    step()
                    during += state
                }
            }
        }

        model.disconnect()

        assertEquals(List<BackupState>(6) { BackupState.Ending }, during)
        gitHub.instead = { null }
        assertEquals(BackupState.Unconnected(Said.Disconnected), state)
    }

    @Test
    fun `a disconnect over a refresh whose answer was lost says that the approval may still hold`() {
        for (again in listOf(false, true)) {
            gitHub.installations.clear()
            gitHub.install(gitHub.repo())
            approve()
            gitHub.expire()
            gitHub.onTheWayBack = { if (it.url.text.endsWith("/access_token")) throw GitHubTrouble.Slow() }
            model.look()
            gitHub.onTheWayBack = {}
            if (again) model.look()

            model.disconnect()

            assertEquals(BackupState.Unconnected(Said.StillValid(Left.Valid(null, null))), state)
        }
    }

    @Test
    fun `changing keeps the one chosen until another is, and touches neither`() {
        val (first, second) = List(2) { gitHub.repo() }
        gitHub.install(first, second)
        approve()
        model.choose(listed.reach.repositories.single { it.id == first.id })

        model.change()
        assertEquals(first.id, chosen?.id)
        assertEquals(first.id, listed.instead?.chosen?.repository?.id)
        model.changeNot()
        assertTrue(state.toString(), state is Using)

        model.change()
        model.choose(listed.reach.repositories.single { it.id == second.id })
        assertEquals(second.id, chosen?.id)
        assertTrue(state.toString(), state is Using)
        assertTrue(gitHub.asked.none { it.startsWith("PUT") || it.startsWith("PATCH") || it.startsWith("DELETE") || it == "POST /user/repos" })
    }

    @Test
    fun `a chosen repository that is made public is said so as the screen shows, and is fit again once it is private`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approve()

        repo.visibility = "public"
        model.look()
        assertEquals(Unfit.PUBLIC, (state as Using.Refused).why)

        repo.visibility = "private"
        model.look()
        assertTrue(state is Using.Fit)
    }

    @Test
    fun `disconnecting says what became of the approval`() {
        gitHub.install(gitHub.repo())
        approve()
        model.disconnect()
        assertEquals(Said.Disconnected, state.said)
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
        assertEquals(repo.fullName, (state as BackupState.MustRenew).repository)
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
        assertEquals(AtGitHub(page = null, Said.NotThisOne), state)
        assertTrue(model.connected.value is Connection.UnderWay)
    }

    /** The press was on its way as the approval came. */
    @Test
    fun `connecting once more over an approval that holds does nothing`() {
        gitHub.install(gitHub.repo())
        approve()

        model.connect()

        assertTrue(state is Using.Fit)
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
            assertFalse(state.asks)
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
        model.choose(listed.reach.repositories.first())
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

        model.choose(listed.reach.repositories.first())

        assertEquals(Said.NotStored, state.said)
        assertTrue(model.connected.value is Connection.Unchosen)
    }

    @Test
    fun `where GitHub did not show a part, the only one seen is not chosen by itself`() {
        val org = gitHub.account()
        gitHub.install(gitHub.repo())
        gitHub.install(gitHub.repo(owner = org), account = org)
        val theirs = gitHub.installations.last().id
        gitHub.instead = { if ("/$theirs/" in it.url.text) FakeGitHub.answer(403, FakeGitHub.message("no")) else null }

        approve()

        assertEquals(1 to true, listed.reach.let { it.repositories.size to it.unread })
        assertNull(chosen)
    }

    @Test
    fun `coming back while changing shows what the account has now, and takes what was asked for`() {
        val first = gitHub.repo()
        gitHub.install(first)
        approve()
        model.change()
        val second = gitHub.repo().also { gitHub.installations.single().repositories += it }

        model.look()

        assertEquals(setOf(first.id, second.id), listed.reach.repositories.map { it.id }.toSet())
        assertEquals("how the one chosen stands is asked too", Using.Fit(model.connected.value!!.chosen!!, null), listed.instead)
        gitHub.onTheWayBack = {
            if (it.method == "POST") {
                gitHub.onTheWayBack = {}
                gitHub.instead = { throw GitHubTrouble.Offline() }
                throw GitHubTrouble.Offline()
            }
        }
        model.make()
        assertEquals(first.id, chosen?.id)
        gitHub.instead = { null }
        model.look()
        assertEquals("campuslife-backup" to true, chosen?.name?.substringAfter("/") to chosen?.made)
    }

    @Test
    fun `leaving the screen while changing makes it unknown how the one chosen stands`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        model.choose(listed.reach.repositories.first())
        model.change()
        assertTrue(listed.instead is Using.Fit)

        model.unseen()
        model.changeNot()

        assertEquals(Using.Unknown(model.connected.value!!.chosen!!, null, null), state)
    }

    /** What is done first ends after the press, which has not had its turn yet. */
    @Test
    fun `a press that waits for its turn is said to be under way until it is done`() {
        gitHub.install()
        val turns = StandardTestDispatcher()
        rig.approved()
        val waits = process(turns)
        waits.look()
        turns.scheduler.advanceUntilIdle()
        val during = mutableListOf<Boolean>()
        gitHub.instead = { null.also { during += waits.state.value.asks } }

        waits.noBrowser()
        waits.make()
        turns.scheduler.advanceUntilIdle()

        assertTrue(waits.state.value is Using.Fit)
        assertTrue("$during", during.isNotEmpty() && during.all { it })
    }

    @Test
    fun `while GitHub is asked about the one that was chosen, no other is chosen over it`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        val turns = StandardTestDispatcher()
        rig.approved()
        val waits = process(turns)
        waits.look()
        turns.scheduler.advanceUntilIdle()
        val (first, second) = (waits.state.value as Choosing.Listed).reach.repositories

        waits.choose(first)
        waits.choose(second)
        turns.scheduler.advanceUntilIdle()

        assertEquals(first.id, waits.connected.value?.chosen?.repository?.id)
    }

    @Test
    fun `one that was chosen is not called private for an answer from before the screen left the front`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        gitHub.instead = { null.also { model.unseen() } }

        model.choose(listed.reach.repositories.first())

        assertEquals(Using.Unknown(model.connected.value!!.chosen!!, null, null), state)
    }

    @Test
    fun `an approval that ends while a repository is made says to connect again`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        gitHub.onTheWayBack = {
            if (it.url.text.endsWith("/user/repos")) {
                gitHub.revokeAll()
                throw GitHubTrouble.Offline()
            }
        }

        model.make()

        assertTrue(state.toString(), ((state as BackupState.MustRenew).said as Said.Trouble).why is GitHubTrouble.Ended)
    }

    @Test
    fun `nothing of an account from before is shown under another approval`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        gitHub.revokeAll()
        model.look()
        gitHub.instead = { if (it.token != null) throw GitHubTrouble.Offline() else null }

        approve()

        assertTrue(state.toString(), state is Choosing.Unlisted && (state.said as Said.Trouble).why is GitHubTrouble.Offline)
    }

    @Test
    fun `an approval is said to be looked at only where the one that is waited for came back`() {
        val during = mutableListOf<BackupState>()
        for (address in listOf<(GitHubUrl) -> String>({ "campuslife://github?code=abc&state=def" }, gitHub::decline, { gitHub.install(gitHub.repo()) })) {
            model.connect()
            val page = pageOf(model)
            atClock = { during += state }
            model.returned(address(page))
            atClock = {}
            model.cancel()
        }
        // Approved, and long ago: the clock is asked twice, before and after that could be said.
        model.connect()
        val page = pageOf(model)
        val late = process()
        late.look()
        time = time.plusSeconds(3601)
        atClock = { during += late.state.value }
        late.returned(gitHub.approve(page))
        atClock = {}

        assertEquals(Said.Late, late.state.value.said)
        assertTrue(during.size > 2 && BackupState.Approving !in during)
    }

    private fun await(until: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!until()) {
            check(System.nanoTime() < end) { "waited in vain" }
            Thread.sleep(10)
        }
    }

    private companion object {
        val NOTHING = FakeGitHub.answer(200, buildJsonObject { putJsonArray("repositories") {} })
    }
}
