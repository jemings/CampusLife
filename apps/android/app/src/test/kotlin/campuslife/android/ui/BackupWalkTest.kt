package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Answer
import campuslife.android.github.Ask
import campuslife.android.github.Connection
import campuslife.android.github.ConnectionFile
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.Repositories
import campuslife.android.github.chosen
import campuslife.android.github.tokens
import campuslife.android.ui.BackupState.Choosing
import campuslife.android.ui.BackupState.Using
import java.io.File
import java.time.Instant
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

        // What is taken out is too rare to walk into: BackupModelTest goes there.
        assertEquals(
            setOf(
                "Reading", "Unconnected", "AtGitHub", "NoBrowser", "Approving", "MustRenew", "Ending", "Unlisted", "Uninstalled", "Listed", "Asked", "Fit", "Refused", "Moved", "Unknown",
                "said Declined", "said NotThisOne", "said Trouble", "said NotDone", "said MaybeMade", "said StillValid", "said Disconnected", "said NoBrowser", "said NotMade", "said NotSeen",
                "fault Taken", "fault Refused", "note HOLDS_BACKUP", "note MADE_BEFORE", "question", "a wish taken back",
            ),
            been - "said Refused" - "fault Hidden",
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

        /** The marks of what was asked for and is not any more, and the repository that the user presses on. */
        private val takenBack = mutableSetOf<String>()
        private var pressed: Long? = null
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

        private fun answered(ask: Ask): Answer {
            if (random.nextInt(10) >= lost) return gitHub.send(ask)
            if (!done && random.nextBoolean()) throw GitHubTrouble.Unreached()
            if (done) gitHub.send(ask)
            throw GitHubTrouble.Offline()
        }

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
                2 -> fold()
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

        private fun fold() {
            val said = state.said
            val chosen = model.connected.value?.chosen?.repository?.id
            val isOver = when (said) {
                is Said.NotDone -> (said.why as? Said.Trouble)?.why.let { it is GitHubTrouble.Unreached || it is GitHubTrouble.Offline }
                is Said.Refused -> gitHub.installations.flatMap { it.repositories }.any { it.id == said.id && it.visibility == "private" }
                else -> return did("the front") { if (random.nextBoolean()) model.unseen() else model.look() }
            }
            val asked = requests
            did("the front") { if (random.nextBoolean()) model.unseen() else model.look() }
            val connection = model.connected.value!!
            if (connection.tokens == null || connection.chosen?.repository?.id != chosen) return
            if (!isOver || requests == asked) assertEquals("the answer to a press", said, state.said)
            if (isOver && requests > asked && lost == 0) assertNotEquals("the answer to a press, which is no longer so", said, state.said)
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
                else -> did("hidden") { gitHub.taken += model.connected.value?.wish?.name ?: listOf("campuslife-backup", "campuslife-backup-2", "mine").random(random) }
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
                .filter { it is Part.Button && it.enabled && it.press != Press.ToRestore || it is Part.Row && it.enabled && it.found.unfit == null || it is Part.End && random.nextInt(4) == 0 || it is Part.NameField }
                // The names are others in every run, and a seed is to be the same walk.
                .sortedBy { part -> (part as? Part.Row)?.let { row -> gitHub.installations.flatMap { it.repositories }.indexOfFirst { it.id == row.found.id } } ?: -1 }
            // One button among many, and the one with the most to go wrong after it.
            val makes = offered.filter { it is Part.Button && it.press == Press.Of.MAKE }
            when (val part = (offered + makes + makes + makes).randomOrNull(random)) {
                is Part.Button -> when (val press = part.press) {
                    is Press.Of -> {
                        if (press == Press.Of.USE_EVEN_SO) pressed = (before as Choosing.Listed).question?.id
                        did("$press") { press.does(model) }
                        val saidAlready = press == Press.Of.MAKE && (before as Choosing.Listed).name.fault == NewName.Fault.Refused
                        assertTrue("$press does nothing in $before", state != before || requests > asked || saidAlready)
                    }
                    is Press.GoOn, Press.ToRestore, is Press.Restoring, is Press.Restore, is Press.BringBack -> error("not in this walk: $press")
                    is Press.Open -> did("a page") { model.opened(noBrowser = random.nextInt(3) == 0) }
                }
                is Part.Row -> {
                    pressed = part.found.id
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
            val before = model.connected.value
            how()
            wished(before, model.connected.value!!)
            val using = state as? Using.Fit ?: return
            if (requests == asked) return
            val repo = gitHub.installations.flatMap { it.repositories }.single { it.id == using.chosen.repository.id }
            assertEquals("$using", "private" to using.chosen.repository.ownerId, repo.visibility to repo.owner.id)
        }

        /** The app uses what was pressed on, what was asked for and not taken back, and the only one there is. */
        private fun wished(before: Connection?, now: Connection) {
            val seen = gitHub.installations.flatMap { it.repositories }
            val chosen = now.chosen?.repository?.id
            if (chosen != null && chosen != before?.chosen?.repository?.id && chosen != pressed) {
                val described = seen.single { it.id == chosen }.description
                assertTrue("$described is chosen by itself", described != null && takenBack.none { it in described } || seen.size == 1)
            }
            pressed = null
            val wish = before?.wish?.takeIf { it != now.wish } ?: return
            if (seen.none { it.id == chosen && wish.mark in it.description.orEmpty() }) {
                takenBack += wish.mark
                been += "a wish taken back"
            }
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
                is BackupState.MustRenew -> connection is Connection.MustRenew && connection.chosen?.repository?.name == now.repository && connection.wish?.name == now.wished
                is Choosing -> now.wish == connection.wish &&
                    if (connection is Connection.Connected) now.instead?.chosen == connection.chosen else connection is Connection.Unchosen && now.instead == null
                is Using -> connection is Connection.Connected && now.chosen == connection.chosen && connection.wish == null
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
            (state as? Choosing.Listed)?.name?.fault?.let { been += "fault ${it.javaClass.simpleName}" }
            if ((state as? Choosing.Listed)?.question != null) been += "question"
        }
    }

    /** What GitHub answers as the connection ends under a request: what it does for it, before or after, or that it does not. */
    private enum class Meanwhile(val refusal: Answer? = null) {
        BEFORE, AFTER,
        NOT_KNOWN(FakeGitHub.answer(401, FakeGitHub.message("Bad credentials"))),
        FORBIDDEN(FakeGitHub.answer(403, FakeGitHub.message("no"))),
        LIMITED(FakeGitHub.answer(429, FakeGitHub.message("limit"), "retry-after" to "60")),
        MISSING(FakeGitHub.answer(404, FakeGitHub.message("Not Found"))),
        INVALID(FakeGitHub.answer(422, FakeGitHub.message("no"))),
        DOWN(FakeGitHub.answer(502, FakeGitHub.message("no"))),
        ENDED(FakeGitHub.answer(200, buildJsonObject { put("error", "bad_refresh_token") })),
    }

    /** The user disconnects at each single request of a refresh, a look, a choice, a change and a making, and may connect another account at once. */
    @Test
    fun `no connection comes back and no token is left, wherever the user disconnects, and the next connection is its own`() {
        for (again in listOf(false, true)) for (meanwhile in Meanwhile.entries) {
            val cuts = generateSequence(0) { it + 1 }.map { at -> Cut(meanwhile, again, at).run() }.takeWhile { it != null }.toList()
            assertTrue("$meanwhile: $cuts", cuts.size >= 12 && cuts.any { "/login/oauth/access_token" in it!! } && cuts.last()!!.startsWith("POST") && "/user/repos" in cuts.last()!!)
        }
    }

    private inner class Cut(private val meanwhile: Meanwhile, private val again: Boolean, private val at: Int) {
        private val gitHub = FakeGitHub(clock)
        private val rig = GitHubRig(gitHub, File(folder.newFolder(), "connection"), clock)
        private var count = 0
        private var cut: String? = null
        private var cutting = false
        private lateinit var next: FakeGitHub.Repo
        private lateinit var access: String
        private lateinit var model: BackupModel

        private fun answer(ask: Ask): Answer {
            if (cutting || ask.url.text.endsWith("/credentials/revoke") || count++ != at) return gitHub.send(ask)
            if (meanwhile == Meanwhile.AFTER) return gitHub.send(ask).also { end(ask) }
            end(ask)
            return meanwhile.refusal ?: gitHub.send(ask)
        }

        private fun end(ask: Ask) {
            cut = "${ask.method} ${ask.url}"
            cutting = true
            thread {
                model.disconnect()
                if (again) connectAnother()
            }.join(20_000)
            cutting = false
        }

        private fun connectAnother() {
            gitHub.user = gitHub.account()
            gitHub.installations.clear()
            next = gitHub.repo()
            gitHub.install(next)
            model.connect()
            val page = model.state.value.page!!
            model.opened()
            model.returned(gitHub.approve(page))
            access = model.connected.value!!.tokens!!.access
        }

        /** The request that it was ended under, if there was one. */
        fun run(): String? {
            gitHub.install(gitHub.repo(), gitHub.repo())
            rig.approved().also { connection -> Repositories(connection).run { choose(gitHub.user.login, reach().repositories.first().id) } }
            gitHub.expire()
            val connection = rig.process(::answer)
            model = BackupModel(connection, CoroutineScope(Dispatchers.Unconfined))
            val steps = listOf(
                model::look,
                model::change,
                { model.choose((model.state.value as Choosing.Listed).reach.repositories.last()) },
                model::change,
                model::make,
            )
            for (step in steps) if (cut == null) step()
            val where = "request $at, $cut, $meanwhile${if (again) ", and another account" else ""}"
            if (cut == null) return null
            val now = connection.now()
            assertEquals(where, now, ConnectionFile(rig.file, rig.key.sealer).read())
            val state = model.state.value
            if (again) {
                assertEquals(where, access to next.id, now.tokens?.access to now.chosen?.repository?.id)
                assertEquals(where, next.id, (state as Using.Fit).chosen.repository.id)
            } else {
                assertEquals(where, Connection.None to BackupState.Unconnected::class, now to state::class)
            }
            assertEquals(where, if (again) 1 else 0, gitHub.valid)
            assertEquals("$where: nothing is made for the one from before", emptyList<String>(), gitHub.own.filter { again && it != next }.map { it.name })
            return cut
        }
    }

    private companion object {
        const val WALKS = 40
        const val STEPS = 60
    }
}
