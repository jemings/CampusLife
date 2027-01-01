package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Ask
import campuslife.android.github.Connection
import campuslife.android.github.ConnectionFile
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.Repositories
import campuslife.android.github.chosen
import campuslife.android.ui.BackupState.Choosing
import campuslife.android.ui.BackupState.Using
import java.io.File
import java.time.Instant
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Many ways through "데이터 백업", with a network that goes, repositories that change and an app that ends on the way. */
@RunWith(AndroidJUnit4::class)
class BackupWalkTest {
    private val clock = TestClock { Instant.parse("2027-01-02T03:00:00Z") }

    @get:Rule
    val folder = TemporaryFolder()

    /** Only what the screen offers is pressed. */
    @Test
    fun `wherever the user goes, what is read is so, each press does something, and no wish makes two repositories`() {
        val been = mutableSetOf<String>()
        repeat(WALKS) { seed -> Walk(Random(seed), been).run { "walk $seed: $it" } }

        // Two that are said are too rare to walk into: BackupModelTest goes there.
        assertEquals(
            setOf(
                "Reading", "Unconnected", "AtGitHub", "NoBrowser", "Approving", "MustRenew", "Ending", "Unlisted", "Uninstalled", "Listed", "Asked", "Fit", "Refused", "Moved", "Unknown",
                "said Declined", "said NotThisOne", "said Trouble", "said MaybeMade", "said StillValid", "said Disconnected", "said NoBrowser",
                "fault TAKEN", "fault REFUSED", "note HOLDS_BACKUP", "note MADE_BEFORE", "question",
            ),
            been - "said Hidden" - "said Refused",
        )
    }

    private inner class Walk(private val random: Random, private val been: MutableSet<String>) {
        private val gitHub = FakeGitHub(clock)
        private val rig = GitHubRig(gitHub, File(folder.newFolder(), "connection"), clock)
        private val users = listOf(gitHub.user, gitHub.account())
        private val trail = mutableListOf<String>()

        /** How much of 10 requests get no answer, and whether GitHub has done then what it was asked. */
        private var lost = 0
        private var done = false
        private var requests = 0
        private var page: GitHubUrl? = null
        private var model = process()
        private val state get() = model.state.value

        private fun process(): BackupModel {
            val connection = rig.process({ ask ->
                requests++
                see(model.state.value)
                check(model.state.value.asks && partsOf(model.state.value).any { it is Part.Spoken && it.waited }) { "GitHub is asked ${ask.method} ${ask.url} while the screen has ${model.state.value}" }
                answered(ask)
            })
            return BackupModel(connection, CoroutineScope(Dispatchers.Unconfined + CoroutineExceptionHandler { _, failure -> crash = failure }))
        }

        /** What would have ended the app. */
        private var crash: Throwable? = null

        private fun answered(ask: Ask) = if (random.nextInt(10) >= lost) gitHub.send(ask) else throw GitHubTrouble.Offline().also { if (done) gitHub.send(ask) }

        /** A repository as users have them: new, with things of the user's own, or with a backup. */
        private fun repo() = gitHub.repo(files = listOf(arrayOf(), arrayOf("diary.md"), arrayOf("campuslife/backup.json")).random(random))

        fun run(where: (String) -> String) = try {
            see(state)
            model.look()
            // Half of the walks begin where there are repositories to choose from.
            if (random.nextBoolean()) {
                gitHub.install(*Array(2) { repo() })
                model.connect()
                model.returned(gitHub.approve(state.page!!.also { model.opened() }))
                model.shown()
            }
            repeat(STEPS) {
                step()
                browse()
                holds()
            }
        } catch (failure: Throwable) {
            throw AssertionError(where(trail.joinToString(" > ")), failure)
        }

        private fun step() {
            when (random.nextInt(16)) {
                0, 1 -> did("the network") { lost = listOf(0, 0, 5, 10).random(random).also { done = random.nextInt(4) > 0 } }
                2 -> did("the front") { if (random.nextBoolean()) model.unseen() else model.look() }
                3 -> did("another process") {
                    if (random.nextInt(8) == 0) rig.key.lose()
                    model = process()
                    model.look()
                }
                4, 5 -> changeAtGitHub()
                6, 7 -> back()
                else -> if (state is BackupState.AtGitHub && random.nextInt(4) > 0) back() else press()
            }
        }

        private fun changeAtGitHub() {
            val mine = gitHub.installations.flatMap { it.repositories }
            when (random.nextInt(11)) {
                0 -> did("revoked") { gitHub.revokeAll() }
                1 -> did("expired") { gitHub.expire() }
                2 -> did("installed") { gitHub.install(*List(random.nextInt(3)) { repo() }.toTypedArray()) }
                3 -> did("one more") { gitHub.installations.randomOrNull(random)?.let { it.repositories += repo() } }
                4 -> did("gone") { gitHub.installations.randomOrNull(random)?.repositories?.removeLastOrNull() }
                5 -> mine.randomOrNull(random)?.let { did("made public or private") { it.visibility = if (it.visibility == "public") "private" else "public" } }
                6 -> mine.randomOrNull(random)?.let { did("given away") { it.owner = gitHub.account() } }
                7 -> mine.randomOrNull(random)?.let { did("renamed") { it.name = FakeGitHub.word("name") } }
                // Repositories of the account that the app does not see.
                else -> did("hidden") { gitHub.taken += listOf("campuslife-backup", "campuslife-backup-2", "mine").random(random) }
            }
        }

        private fun back() = did("back from GitHub") {
            val page = page ?: return@did
            if (random.nextInt(8) == 0) gitHub.user = users.random(random)
            val address = when (random.nextInt(6)) {
                0 -> gitHub.decline(page)
                1 -> "campuslife://github?code=abc&state=def"
                2 -> gitHub.install(gitHub.repo())
                else -> gitHub.approve(page)
            }
            model.returned(address)
            assertTrue(model.arrived.value)
            model.shown()
        }

        private fun press() {
            val before = state
            val asked = requests
            val offered = partsOf(state, waited = true)
                .filter { it is Part.Button && it.enabled || it is Part.Row && it.enabled && it.found.unfit == null || it is Part.End && random.nextInt(4) == 0 || it is Part.NameField }
                // The names are others in every run, and a seed is to be the same walk.
                .sortedBy { part -> (part as? Part.Row)?.let { row -> gitHub.installations.flatMap { it.repositories }.indexOfFirst { it.id == row.found.id } } ?: -1 }
            when (val part = offered.randomOrNull(random)) {
                is Part.Button -> when (val press = part.press) {
                    is Press.Of -> {
                        did("$press") { press.does(model) }
                        val saidAlready = press == Press.Of.MAKE && (before as Choosing.Listed).name.fault == NewName.Fault.REFUSED
                        assertTrue("$press does nothing in $before", state != before || requests > asked || saidAlready)
                    }
                    is Press.Open -> did("a page") { if (random.nextInt(3) == 0) model.noBrowser() }
                }
                is Part.Row -> {
                    did("a repository") { model.choose(part.found) }
                    assertTrue("nothing is asked of ${part.found}", requests > asked)
                }
                is Part.End -> did("the end") { model.disconnect() }
                is Part.NameField -> did("a name") { model.rename(listOf("mine", "campuslife-backup", "no name").random(random)) }
                else -> Unit
            }
        }

        /** What the screen does with a page that is to be opened. */
        private fun browse() {
            val opened = state.page ?: return
            val noBrowser = random.nextInt(6) == 0
            model.opened(noBrowser)
            if (!noBrowser && "/authorize" in opened.text) page = opened
        }

        private fun did(what: String, how: () -> Unit) {
            trail += what
            val asked = requests
            how()
            val using = state as? Using.Fit ?: return
            if (requests == asked) return
            val repo = gitHub.installations.flatMap { it.repositories }.single { it.id == using.chosen.repository.id }
            assertEquals("$using", "private" to using.chosen.repository.ownerId, repo.visibility to repo.owner.id)
        }

        private fun holds() {
            crash?.let { throw it }
            val now = state
            see(now)
            trail += now.javaClass.simpleName
            assertTrue("$now is no rest", !now.asks && now != BackupState.Reading)
            val connection = model.connected.value!!
            val fits = when (now) {
                is BackupState.Unconnected -> connection == Connection.None
                is BackupState.AtGitHub, BackupState.NoBrowser -> connection is Connection.UnderWay
                is BackupState.MustRenew -> connection is Connection.MustRenew && connection.chosen?.repository?.name == now.repository
                is Choosing -> if (connection is Connection.Connected) now.instead?.chosen == connection.chosen else connection is Connection.Unchosen && now.instead == null
                is Using -> connection is Connection.Connected && now.chosen == connection.chosen
                BackupState.Reading, BackupState.Approving, BackupState.Ending -> false
            }
            assertTrue("$now over $connection", fits)
            assertEquals(connection, ConnectionFile(rig.file, rig.key.sealer).read())
            if (connection == Connection.None) {
                if (now.said !is Said.StillValid) assertEquals("nothing says that an approval is left", 0, gitHub.valid)
                gitHub.revokeAll()
            }
            val marks = gitHub.installations.flatMap { it.repositories }.mapNotNull { it.description }
            assertEquals("made twice", marks.toSet().size, marks.size)
        }

        private fun see(state: BackupState) {
            been += state.javaClass.simpleName
            state.said?.let { been += "said ${it.javaClass.simpleName}" }
            (state as? Using)?.note?.let { been += "note $it" }
            (state as? Choosing.Listed)?.name?.fault?.let { been += "fault $it" }
            if ((state as? Choosing.Listed)?.question != null) been += "question"
        }
    }

    /** The user disconnects before or after each single request of a refresh, a look, a change and a making. */
    @Test
    fun `no connection comes back and no token is left, wherever the user disconnects`() {
        var runs = 0
        for (after in listOf(false, true)) for (at in 0 until 30) {
            val gitHub = FakeGitHub(clock)
            val rig = GitHubRig(gitHub, File(folder.newFolder(), "connection"), clock)
            gitHub.install(gitHub.repo(), gitHub.repo())
            rig.approved().also { connection -> Repositories(connection).run { choose(gitHub.user.login, reach().repositories.first().id) } }
            gitHub.expire()
            var count = 0
            var cut: String? = null
            lateinit var model: BackupModel
            fun end(ask: Ask) {
                cut = ask.url.text
                thread { model.disconnect() }.join(5_000)
            }
            val connection = rig.process({ ask ->
                val mine = if (ask.url.text.endsWith("/credentials/revoke")) -1 else count++
                if (mine == at && !after) end(ask)
                gitHub.send(ask).also { if (mine == at && after) end(ask) }
            })
            model = BackupModel(connection, CoroutineScope(Dispatchers.Unconfined))
            model.look()
            model.change()
            model.make()
            if (cut == null) continue
            runs++
            val where = "request $at, $cut, ${if (after) "after" else "before"} GitHub's answer"
            assertEquals(where, Connection.None, connection.now())
            assertEquals(where, Connection.None, ConnectionFile(rig.file, rig.key.sealer).read())
            assertEquals(where, 0, gitHub.valid)
        }
        assertTrue("$runs", runs >= 14)
    }

    private companion object {
        const val WALKS = 40
        const val STEPS = 60
    }
}
