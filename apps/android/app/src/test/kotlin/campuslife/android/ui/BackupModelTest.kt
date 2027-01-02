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
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

        assertEquals(Said.Refused(repos[0].id, repos[0].fullName, Unfit.PUBLIC), state.said)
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
        assertEquals(NewName.Fault.Taken to "campuslife-backup-2", listed.name.fault to listed.offered)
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

        assertEquals(NewName.Fault.Refused to "내 백업", listed.name.fault to listed.offered)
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
        assertEquals(NewName.Fault.Taken to "campuslife-backup-2", listed.name.fault to listed.offered)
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
    fun `asking again settles whether one was made, and says that it is not there`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST" || "/repos/" in it.url.text) throw GitHubTrouble.Offline() else null }
        model.make()
        assertEquals(Said.MaybeMade("campuslife-backup"), state.said)
        gitHub.instead = { null }

        model.look()

        assertEquals(Said.NotMade("campuslife-backup"), state.said)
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
        val next = process().also { it.look() }
        assertEquals("the next process says why", Said.NotMade("campuslife-backup"), next.state.value.said)
        model.make()
        assertEquals("campuslife-backup", chosen?.name?.substringAfter("/"))
    }

    @Test
    fun `one that was not made is made by the next press`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        assertTrue("nothing was made, and why", ((state.said as Said.NotDone).why as Said.Trouble).why is GitHubTrouble.Offline)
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
    fun `nor does one that the app does not see`() {
        gitHub.install()
        gitHub.taken += "mine"
        approve()
        model.rename("mine")
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.make()
        gitHub.instead = { null.also { _ -> if (it.method == "POST") model.rename("my-own") } }

        model.make()

        assertEquals(NewName.Fault.Hidden("mine") to "my-own", listed.name.fault to listed.offered)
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

        assertEquals(NewName.Fault.Taken to "campuslife-backup-2", listed.name.fault to listed.offered)
        assertNull(chosen)
        model.make()
        assertEquals("campuslife-backup-2", chosen?.name?.substringAfter("/"))
    }

    @Test
    fun `that the name went to another one meanwhile does not hide why none was made`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        gitHub.instead = { if (it.method == "POST") FakeGitHub.answer(403, FakeGitHub.message("no")) else null }
        model.make()
        val said = state.said
        assertTrue(said is Said.NotDone)
        val theirs = gitHub.repo("campuslife-backup")
        gitHub.instead = { if (it.url.text.endsWith("/repos/${gitHub.user.login}/campuslife-backup")) FakeGitHub.answer(200, FakeGitHub.repoJson(theirs)) else null }

        model.look()

        assertEquals(NewName.Fault.Taken to said, listed.name.fault to state.said)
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
        assertEquals(NewName.Fault.Hidden("campuslife-backup"), listed.name.fault)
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
        assertEquals("that it is waited for", Said.NotSeen("campuslife-backup"), state.said)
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

        assertEquals(Said.NotDone(Said.NotStored), state.said)
        assertTrue(model.connected.value is Connection.Unchosen)
        model.look()
        assertEquals("until the next press", Said.NotDone(Said.NotStored), state.said)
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

        val renew = state as BackupState.MustRenew
        assertTrue(state.toString(), (renew.said as Said.Trouble).why is GitHubTrouble.Ended)
        assertEquals("and what is waited for", "campuslife-backup", renew.wished)
        assertEquals("the next process too", "campuslife-backup", (process().also { it.look() }.state.value as BackupState.MustRenew).wished)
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

    /** "만들기" is under way as the phone is folded, and GitHub turns it down. */
    @Test
    fun `what a press came to is said until the next press, however often the phone is folded`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        val turns = StandardTestDispatcher()
        rig.approved()
        val folded = process(turns)
        fun fold() {
            folded.unseen()
            folded.look()
            turns.scheduler.advanceUntilIdle()
        }
        fold()
        gitHub.instead = { if (it.method == "POST") FakeGitHub.answer(403, FakeGitHub.message("no")) else null }

        folded.make()
        fold()

        val said = folded.state.value.said as Said.NotDone
        assertTrue((said.why as Said.Trouble).why is GitHubTrouble.Forbidden)
        fold()
        assertEquals("said", said, folded.state.value.said)
        gitHub.instead = { null.also { assertEquals("while GitHub is asked", said, folded.state.value.said) } }
        fold()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        fold()
        assertEquals("where the list could not be read", said, folded.state.value.said)

        gitHub.instead = { null }
        Press.Of.LOOK.does(folded)
        assertNull(folded.state.value.said)
        turns.scheduler.advanceUntilIdle()
        assertNull(folded.state.value.said)
    }

    @Test
    fun `that one cannot be chosen is said until the next press too`() {
        val repos = List(3) { gitHub.repo() }
        gitHub.install(*repos.toTypedArray())
        approve()
        repos[0].visibility = "public"
        model.choose(listed.reach.repositories.single { it.id == repos[0].id })

        repeat(2) { model.look() }

        assertEquals(Said.Refused(repos[0].id, repos[0].fullName, Unfit.PUBLIC), state.said)
        gitHub.installations.single().repositories.clear()
        gitHub.installations.clear()
        model.look()
        assertEquals("where nothing is seen any more", Said.Refused(repos[0].id, repos[0].fullName, Unfit.PUBLIC), (state as Choosing.Uninstalled).said)
        gitHub.install(*repos.toTypedArray())
        model.look()
        model.choose(listed.reach.repositories.single { it.id == repos[1].id })
        assertNull(state.said)
    }

    /** The list tells it of the number: the name can be another one by then. */
    @Test
    fun `that one cannot be chosen is over once GitHub shows that it can`() {
        val repos = List(3) { gitHub.repo() }
        gitHub.install(*repos.toTypedArray())
        approve()
        repos[0].visibility = "public"
        model.choose(listed.reach.repositories.single { it.id == repos[0].id })
        assertTrue(state.said is Said.Refused)

        repos[0].visibility = "private"
        repos[0].name = "renamed"
        model.look()

        assertNull(state.said)
    }

    @Test
    fun `what kept a press from reaching GitHub is over once GitHub answers, and what GitHub said of it is not`() {
        val over = listOf(
            GitHubTrouble.Unreached(), GitHubTrouble.Offline(), GitHubTrouble.Slow(), GitHubTrouble.NotTrusted(), GitHubTrouble.Down(502), GitHubTrouble.Limited(61),
        )
        val stays = listOf(GitHubTrouble.Forbidden(403), GitHubTrouble.Invalid(null, false), GitHubTrouble.Strange("synthetic"))
        val repo = gitHub.repo()
        gitHub.install(repo, gitHub.repo())
        approve()
        fun fails(why: GitHubTrouble, press: () -> Unit) {
            gitHub.instead = { throw why }
            press()
            assertEquals(Said.NotDone(Said.Trouble(why)), state.said)
            model.look()
            assertEquals("while GitHub does not answer", Said.NotDone(Said.Trouble(why)), state.said)
            gitHub.instead = { null }
            model.look()
        }
        for (why in over + stays) {
            fails(why) { model.choose(listed.reach.repositories.first()) }
            assertEquals("$why", why in over, state.said == null)
        }
        model.choose(listed.reach.repositories.single { it.id == repo.id })
        repo.owner = gitHub.account()
        model.look()
        for (why in over + stays) {
            fails(why, model::keep)
            assertEquals("$why, of the one in use", (why in over) to true, (state.said == null) to (state is Using.Moved))
        }
        model.change()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.choose(listed.reach.repositories.first { it.unfit == null && it.ownerId == gitHub.user.id })
        gitHub.instead = { null }
        gitHub.installations.clear()
        model.look()
        assertEquals("where nothing is seen any more", Choosing.Uninstalled::class to null, state::class to state.said)
    }

    /** GitHub's own pages are where the user mends what GitHub refused. */
    @Test
    fun `a page of GitHub's that opens ends what was said, as a press does`() {
        val repos = List(3) { gitHub.repo() }
        gitHub.install(*repos.toTypedArray())
        approve()
        val answers = listOf<() -> Unit>(
            { model.opened(noBrowser = true) },
            {
                gitHub.instead = { if (it.method == "POST") FakeGitHub.answer(403, FakeGitHub.message("no")) else null }
                model.make()
                gitHub.instead = { null }
            },
            {
                repos[0].visibility = "public"
                model.choose(listed.reach.repositories.single { it.id == repos[0].id })
            },
        )
        for (answer in answers) {
            answer()
            val said = state.said
            assertTrue("$said", said is Said.Answer)
            model.look()
            assertEquals("folded", said, state.said)

            model.opened()
            assertNull(state.said)
            model.look()
            assertNull(state.said)

            answer()
            gitHub.instead = {
                model.opened()
                assertTrue("still asked", state.asks)
                null
            }
            model.look()
            gitHub.instead = { null }
            assertNull("opened while GitHub was asked", state.said)
        }
        answers[1]()
        model.opened(noBrowser = true)
        assertEquals(Said.NoBrowser, state.said)
    }

    @Test
    fun `why the one that holds other things was not taken is said until the next press`() {
        val diary = gitHub.repo(files = arrayOf("diary.md"))
        gitHub.install(diary, gitHub.repo())
        approve()
        model.choose(listed.reach.repositories.single { it.id == diary.id })
        gitHub.instead = { FakeGitHub.answer(403, FakeGitHub.message("no")) }
        model.chooseEvenSo()
        gitHub.instead = { null }
        val said = state.said
        assertTrue("$said", said is Said.NotDone)

        model.unseen()
        model.look()

        assertEquals(said, state.said)
    }

    @Test
    fun `that the approval has ended goes before what a press came to`() {
        val repos = List(3) { gitHub.repo() }
        gitHub.install(*repos.toTypedArray())
        approve()
        repos[0].visibility = "public"
        model.choose(listed.reach.repositories.single { it.id == repos[0].id })
        gitHub.revokeAll()

        model.look()

        assertTrue(state.toString(), ((state as BackupState.MustRenew).said as Said.Trouble).why is GitHubTrouble.Ended)
    }

    @Test
    fun `what kept the list from being read is over as soon as it is`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        for (ask in listOf(BackupModel::look, BackupModel::lookAgain)) {
            gitHub.instead = { throw GitHubTrouble.Offline() }
            ask(model)
            assertTrue(state.said is Said.Trouble)
            gitHub.instead = { null }
            model.look()
            assertNull(state.said)
        }
        model.choose(listed.reach.repositories.first())
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.change()
        assertTrue(state.said is Said.Trouble)
        gitHub.instead = { null }
        model.look()
        assertNull(state.said)
        assertEquals(2, listed.reach.repositories.size)
    }

    @Test
    fun `a press that could not go on with a transferred repository is answered until the next`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approve()
        repo.owner = gitHub.account()
        model.look()
        gitHub.instead = { FakeGitHub.answer(403, FakeGitHub.message("no")) }
        model.keep()
        gitHub.instead = { null }
        val said = state.said as Said.NotDone

        model.unseen()
        assertEquals(said, state.said)
        model.look()

        assertEquals(said, (state as Using.Moved).said)
        model.change()
        model.changeNot()
        assertNull("two presses later", state.said)
        gitHub.instead = { FakeGitHub.answer(403, FakeGitHub.message("no")) }
        model.keep()
        gitHub.instead = { null }
        model.look()
        assertTrue(state is Using.Moved && state.said is Said.NotDone)
        val during = mutableListOf<Said?>()
        gitHub.instead = { null.also { during += state.said } }
        model.keep()
        assertTrue("$during", during.isNotEmpty() && during.all { it == null })
        assertEquals(Using.Fit(model.connected.value!!.chosen!!, null), state)
    }

    /** The first press had no answer, so which of the two it is cannot be told. */
    @Test
    fun `where the app does not see the one of a name the next name is filled in, and it is said until it is no longer so`() {
        gitHub.install()
        gitHub.taken += "campuslife-backup"
        approve()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.make()
        gitHub.instead = { null }

        model.make()

        val hidden = NewName.Fault.Hidden("campuslife-backup")
        assertEquals(hidden to "campuslife-backup-2", listed.name.fault to listed.offered)
        model.lookAgain()
        model.look()
        assertEquals(hidden to "campuslife-backup-2", listed.name.fault to listed.offered)
        assertEquals("and that it is waited for", Said.NotMade("campuslife-backup"), state.said)
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.lookAgain()
        assertEquals(hidden, listed.name.fault)
        assertTrue("the press is answered", (state.said as Said.Trouble).why is GitHubTrouble.Offline)
        gitHub.instead = { null }
        model.rename("campuslife-backup-2")
        assertEquals(hidden, listed.name.fault)

        model.make()

        assertEquals("campuslife-backup-2", chosen?.name?.substringAfter("/"))
    }

    @Test
    fun `where the phone cannot store that a repository is no longer asked for the change stays open, and it is said`() {
        val first = gitHub.repo()
        gitHub.install(first)
        approve()
        model.change()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        gitHub.instead = { null }
        val partial = File(folder.root, "connection.partial").also { it.mkdirs() }

        model.changeNot()

        assertEquals(Said.NotDone(Said.NotStored), state.said)
        assertEquals(first.id, listed.instead?.chosen?.repository?.id)
        partial.delete()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        val next = process().also { it.look() }
        assertTrue(next.state.value is Choosing.Unlisted)
        partial.mkdirs()
        next.changeNot()
        partial.delete()
        gitHub.instead = { null }
        next.look()
        assertEquals("until the next press", Choosing.Listed::class to Said.NotDone(Said.NotStored), next.state.value::class to next.state.value.said)
        next.changeNot()
        assertEquals(first.id to null, (next.state.value as Using).chosen.repository.id to next.connected.value!!.wish)
    }

    /** At the phone both come from the main thread, and are done on others. */
    @Test
    fun `no attempt is left of a press on connect that the user ended at once`() {
        repeat(300) {
            ConnectionFile(rig.file, rig.key.sealer).write(Connection.MustRenew(null, loose = true))
            val connection = rig.process()
            val each = BackupModel(connection, CoroutineScope(Dispatchers.Unconfined)).also { it.look() }
            val both = CyclicBarrier(2)
            val other = thread { both.await().also { each.connect() } }
            both.await()
            // At once most often, which is where the two meet.
            repeat(it % 4 * 5) { Thread.onSpinWait() }
            each.disconnect()
            other.join()

            // The other thread may have come only after the end, and then it is a press on "GitHub 연결".
            val now = connection.now()
            if (each.state.value is AtGitHub) assertNull((now as Connection.UnderWay).renews) else assertEquals(Connection.None to BackupState.Unconnected::class, now to each.state.value::class)
        }
    }

    @Test
    fun `one that went to another account and became public meanwhile is refused, and the screen waits no more`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        approve()
        repo.owner = gitHub.account()
        model.look()
        assertTrue(state is Using.Moved)
        repo.visibility = "public"

        model.keep()

        assertEquals(Unfit.PUBLIC, (state as Using.Refused).why)
    }

    @Test
    fun `a name that GitHub refuses is said to be`() {
        gitHub.install()
        approve()
        gitHub.instead = { if (it.method == "POST" && it.url.text.endsWith("/user/repos")) NO_SUCH_NAME else null }

        model.make()

        assertEquals(NewName.Fault.Refused to "campuslife-backup", listed.name.fault to listed.offered)
        gitHub.instead = { throw GitHubTrouble.Unreached() }
        model.make()
        assertTrue("another press has another answer", state.said is Said.NotDone && listed.name.fault == null)
    }

    @Test
    fun `that a name cannot be had is over once another is typed`() {
        gitHub.install(gitHub.repo("taken"), gitHub.repo())
        approve()
        for ((name, fault) in listOf("no name" to NewName.Fault.Refused, "taken" to NewName.Fault.Taken)) {
            model.rename(name)
            model.make()
            assertEquals(fault, listed.name.fault)

            model.rename("mine")
            assertNull(listed.name.fault)
        }
    }

    /** The user typed another name meanwhile, which stays. */
    @Test
    fun `that the app does not see one of a name is over once it does`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        gitHub.taken += "campuslife-backup"
        approve()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.make()
        gitHub.instead = { null }
        model.make()
        model.rename("mine")
        assertEquals(NewName.Fault.Hidden("campuslife-backup"), listed.name.fault)

        gitHub.installations.single().repositories += gitHub.repo("campuslife-backup")
        model.look()

        assertEquals(NewName("mine", typed = true), listed.name)
        assertNull("nor is it waited for", state.said)
    }

    @Test
    fun `that GitHub takes no such name stays while the one asked for before goes to another`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        gitHub.instead = { null }
        model.rename("no name")
        model.make()

        gitHub.installations.single().repositories += gitHub.repo("campuslife-backup")
        model.look()

        assertEquals(NewName("no name", typed = true, NewName.Fault.Refused), listed.name)
    }

    /** Whether the list can be read, the app is installed, or there is another sentence to say. */
    @Test
    fun `that one is waited for is said wherever a repository is chosen, until it is no more`() {
        fun waitsFor(said: Said.Awaited) = assertEquals(said, (state as Choosing).awaited)
        val again = Said.NotMade("campuslife-backup")
        val elsewhere = Said.NotSeen("campuslife-backup")
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        model.make()
        waitsFor(again)
        assertTrue("beside why", state.said is Said.NotDone)

        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Unreached() else null }
        model.make()
        gitHub.instead = { null }
        model.look()
        assertEquals("alone", again, state.said)
        model.noBrowser()
        waitsFor(again)

        val installed = gitHub.installations.toList()
        gitHub.installations.clear()
        model.look()
        assertTrue(state is Choosing.Uninstalled)
        waitsFor(elsewhere)
        val others = gitHub.account()
        gitHub.install(gitHub.repo(owner = others), gitHub.repo(owner = others), account = others)
        model.look()
        assertEquals("where the app makes none", false, listed.reach.makes)
        waitsFor(elsewhere)
        gitHub.instead = { throw GitHubTrouble.Offline() }
        val next = process().also { it.look() }.state.value as Choosing.Unlisted
        assertEquals(elsewhere, next.awaited)
        gitHub.instead = { null }
        gitHub.installations.clear()
        gitHub.installations += installed

        val first = gitHub.user
        gitHub.revokeAll()
        model.look()
        gitHub.user = gitHub.account()
        gitHub.install(gitHub.repo(), gitHub.repo())
        approve()
        assertEquals("under an account that makes", true, listed.reach.makes)
        waitsFor(elsewhere)
        gitHub.user = first
        gitHub.revokeAll()
        model.look()
        approve()
        waitsFor(again)

        model.choose(listed.reach.repositories.first())
        model.change()
        assertNull((state as Choosing).awaited)
    }

    @Test
    fun `while GitHub is asked for something new, nothing from before is said`() {
        val diary = gitHub.repo(files = arrayOf("diary.md"))
        val presses = listOf<() -> Unit>(
            { model.make() }, { model.choose(listed.reach.repositories.single { it.id == diary.id }) }, { model.chooseEvenSo() },
        )
        gitHub.install(diary, gitHub.repo())
        approve()
        for (press in presses) {
            if (press == presses.last()) model.choose(listed.reach.repositories.single { it.id == diary.id })
            gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
            model.make()
            val during = mutableListOf<Said?>()
            gitHub.instead = {
                during += state.said
                throw GitHubTrouble.Unreached()
            }
            press()
            gitHub.instead = { null }
            assertTrue("$during", during.isNotEmpty() && during.all { it == null })
        }
    }

    /** The tokens are new ones by then, and the list does not show it. */
    @Test
    fun `eight hours later the one that was asked for is still known`() {
        makeWithoutAnswer()
        gitHub.expire()
        gitHub.instead = { if ("/repositories?" in it.url.text) NOTHING else null }

        val next = process().also { it.look() }

        assertEquals(made.single().id to true, next.connected.value!!.chosen!!.repository.let { it.id to it.made })
    }

    @Test
    fun `the question about a repository is over once it cannot be used, or the user is told why`() {
        val diary = gitHub.repo(files = arrayOf("diary.md"))
        gitHub.install(diary, gitHub.repo())
        approve()
        fun ask() = model.choose(listed.reach.repositories.single { it.id == diary.id })
        ask()
        assertEquals(diary.id, listed.question?.id)

        diary.visibility = "public"
        model.chooseEvenSo()
        assertEquals(Said.Refused(diary.id, diary.fullName, Unfit.PUBLIC) to null, state.said to listed.question)

        diary.visibility = "private"
        model.look()
        ask()
        diary.archived = true
        model.look()
        assertNull(listed.question)
    }

    @Test
    fun `GitHub's page that installs the app opens once, and not again as the phone is folded`() {
        approve()
        assertEquals(GitHubConnection.INSTALL, state.page)

        model.opened()
        assertNull(state.page)

        model.unseen()
        model.look()
        assertNull(state.page)
    }

    @Test
    fun `where the app is taken from the account while the user is changing, the one chosen can still be kept`() {
        gitHub.install(gitHub.repo())
        approve()
        model.change()
        val before = chosen
        gitHub.installations.clear()

        model.look()

        assertEquals(before, (state as Choosing.Uninstalled).instead?.chosen?.repository)
        model.changeNot()
        assertEquals(before, (state as Using).chosen.repository)
    }

    @Test
    fun `several looks at once are one`() {
        gitHub.install(gitHub.repo(), gitHub.repo())
        val turns = StandardTestDispatcher()
        rig.approved()
        val waits = process(turns)

        repeat(5) { waits.look() }
        turns.scheduler.advanceUntilIdle()

        assertEquals(1, gitHub.asked.count { it == "GET /user/installations" })
    }

    /** The worker to come chooses nothing, but the connection is not the screen's alone. */
    @Test
    fun `a word about one repository is not said of another`() {
        gitHub.install(gitHub.repo(files = arrayOf("campuslife/backup.json")))
        val connection = rig.process()
        val shared = BackupModel(connection, CoroutineScope(Dispatchers.Unconfined))
        rig.approved(connection)
        shared.look()
        assertEquals(Note.HOLDS_BACKUP, (shared.state.value as Using).note)
        val others = List(2) { gitHub.repo() }.onEach { gitHub.installations.single().repositories += it }
        val repositories = Repositories(connection)

        repositories.choose(gitHub.user.login, others[0].id)
        shared.look()
        assertEquals(others[0].id to null, (shared.state.value as Using.Fit).let { it.chosen.repository.id to it.note })

        repositories.choose(gitHub.user.login, gitHub.installations.single().repositories[0].id)
        shared.look()
        shared.change()
        shared.choose((shared.state.value as Choosing.Listed).reach.repositories.single { it.id == others[1].id })
        shared.change()
        shared.choose((shared.state.value as Choosing.Listed).reach.repositories.single { it.id == gitHub.installations.single().repositories[0].id })
        assertEquals(Note.HOLDS_BACKUP, (shared.state.value as Using).note)
        var once = false
        gitHub.instead = { ask ->
            if (!once && ask.url.text.contains("/repositories/")) {
                once = true
                repositories.choose(gitHub.user.login, others[0].id)
            }
            null
        }
        shared.look()
        assertEquals(others[0].id to null, (shared.state.value as Using.Fit).let { it.chosen.repository.id to it.note })
    }

    /** It was looked up before the screen left the front, and is not known to be private since. */
    @Test
    fun `one that came after all is not called private for an answer from before the screen left the front`() {
        makeWithoutAnswer()
        gitHub.instead = { null.also { _ -> if ("/repos/" in it.url.text) model.unseen() } }

        model.look()

        assertEquals(Using.Unknown(model.connected.value!!.chosen!!, null, Note.MADE_BEFORE), state)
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
        val NO_SUCH_NAME = FakeGitHub.answer(
            422,
            buildJsonObject {
                putJsonArray("errors") {
                    addJsonObject {
                        put("field", "name")
                        put("code", "custom")
                        put("message", "name is reserved")
                    }
                }
            },
        )
    }
}
