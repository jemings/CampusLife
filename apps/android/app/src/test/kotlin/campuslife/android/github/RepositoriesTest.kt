package campuslife.android.github

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Repositories.Choice
import campuslife.android.github.Repositories.Standing
import campuslife.android.github.Repositories.Wished
import campuslife.android.ui.TestClock
import java.io.File
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Which repositories there are to choose from, and when the one chosen may be written to. */
@RunWith(AndroidJUnit4::class)
class RepositoriesTest {
    private val clock = TestClock { Instant.parse("2027-01-02T03:00:00Z") }

    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val gitHub = FakeGitHub(clock)

    private val rig by lazy { GitHubRig(gitHub, File(folder.root, "connection"), clock) }
    private val connection by lazy { rig.approved() }
    private val repositories by lazy { Repositories(connection) }
    private val me get() = gitHub.user.login
    private val mine get() = Account(gitHub.user.id, me)

    @Before
    fun connect() {
        connection
        gitHub.asked.clear()
    }

    @Test
    fun `an account with the app installed nowhere shows none`() {
        assertEquals(Reach(mine, emptyList(), installed = false, makes = false, narrow = null, more = false, unread = false), repositories.reach())
    }

    @Test
    fun `the repositories of every installation are listed by name, beyond the first page`() {
        val many = List(130) { gitHub.repo("r%03d".format(it)) }
        val org = gitHub.account()
        val theirs = gitHub.repo("theirs", org)
        gitHub.install(*many.shuffled().toTypedArray())
        gitHub.install(theirs, account = org)

        val reach = repositories.reach()

        assertEquals((many + theirs).map { it.fullName }.sorted(), reach.repositories.map { it.name })
        assertTrue(reach.installed && reach.makes && !reach.more)
        assertNull(reach.narrow)
    }

    @Test
    fun `an installation that is suspended, or is another account's, makes no repository`() {
        gitHub.install(gitHub.repo())
        gitHub.installations.single().suspended = true
        assertFalse(repositories.reach().installed)

        val org = gitHub.account()
        gitHub.install(gitHub.repo(owner = org), account = org)
        assertEquals(true to false, repositories.reach().let { it.installed to it.makes })
    }

    @Test
    fun `an app that sees every repository is led to the page that narrows it`() {
        gitHub.install(gitHub.repo(), all = true)

        assertEquals("https://github.com/settings/installations/${gitHub.installations.single().id}", repositories.reach().narrow?.text)
    }

    @Test
    fun `each repository that cannot be used says why`() {
        val all = Unfit.entries.associateWith { gitHub.repo() }
        all.getValue(Unfit.PUBLIC).visibility = "public"
        all.getValue(Unfit.INTERNAL).visibility = "internal"
        all.getValue(Unfit.ARCHIVED).archived = true
        all.getValue(Unfit.DISABLED).disabled = true
        all.getValue(Unfit.READ_ONLY).push = false
        gitHub.install(*all.values.toTypedArray())

        val seen = repositories.reach().repositories.associate { it.id to it.unfit }

        for (why in listOf(Unfit.PUBLIC, Unfit.INTERNAL, Unfit.ARCHIVED, Unfit.DISABLED, Unfit.READ_ONLY)) {
            assertEquals(why, seen[all.getValue(why).id])
            assertEquals(Choice.Refused(all.getValue(why).id, all.getValue(why).fullName, why), repositories.choose(me, all.getValue(why).id))
            assertEquals(Choice.Refused(all.getValue(why).id, all.getValue(why).fullName, why), repositories.choose(me, all.getValue(why).id, evenSo = true))
        }
        assertNull(seen[all.getValue(Unfit.GONE).id])
        assertTrue(connection.now() is Connection.Unchosen)
    }

    @Test
    fun `a repository made public between the list and the press is not chosen`() {
        val repo = gitHub.repo()
        gitHub.install(repo)
        repositories.reach()
        repo.visibility = "public"

        assertEquals(Choice.Refused(repo.id, repo.fullName, Unfit.PUBLIC), repositories.choose(me, repo.id))

        assertTrue(connection.now() is Connection.Unchosen)
    }

    @Test
    fun `an empty or a new repository is chosen, and remembered by its number`() {
        for (repo in listOf(gitHub.repo(), gitHub.repo(files = arrayOf("README.md", "LICENSE", ".gitignore")))) {
            gitHub.install(repo)
            val made = repositories.choose(me, repo.id) as Choice.Made
            assertFalse(made.backup)
            assertEquals(Chosen(me, Repository(repo.id, gitHub.user.id, repo.fullName, made = false)), rig.process().now().chosen)
        }
    }

    @Test
    fun `one that holds other things is told of first, and chosen only when the user says so`() {
        val repo = gitHub.repo(files = arrayOf("README.md", "notes/2026/a.md", "campuslife/mine.txt"))
        gitHub.install(repo)

        assertEquals(Choice.HoldsOther(Found(repo.id, gitHub.user.id, repo.fullName, null, repo.branch)), repositories.choose(me, repo.id))
        assertTrue(connection.now() is Connection.Unchosen)

        assertTrue(repositories.choose(me, repo.id, evenSo = true) is Choice.Made)
        assertEquals(repo.id, connection.now().chosen?.repository?.id)
    }

    @Test
    fun `one that holds a backup is said to, and nothing of it is read`() {
        val repo = gitHub.repo(files = arrayOf("campuslife/backup.json", "campuslife/rows/item/ab/abcd.json", "other.md"))
        gitHub.install(repo)

        assertTrue((repositories.choose(me, repo.id) as Choice.Made).backup)

        assertEquals(
            listOf("GET /repositories/${repo.id}", "GET /repositories/${repo.id}/contents/", "GET /repositories/${repo.id}/contents/campuslife"),
            gitHub.asked,
        )
    }

    @Test
    fun `a new repository is private, has a branch, is chosen, and is known to be the app's own`() {
        gitHub.install()

        val wished = repositories.make(mine, "campuslife-backup") as Wished.Ours
        assertFalse(wished.late)
        val made = wished.choice as Choice.Made

        val repo = gitHub.installations.single().repositories.single()
        assertEquals("private" to setOf("README.md"), repo.visibility to repo.files.keys)
        assertEquals(Chosen(me, Repository(repo.id, gitHub.user.id, repo.fullName, made = true)), made.chosen)
        assertEquals(made.chosen, rig.process().now().chosen)
        // Chosen once more, it is still the app's own; in place of another, nothing says so.
        assertTrue((repositories.choose(me, repo.id) as Choice.Made).chosen.repository.made)
    }

    @Test
    fun `a name that is taken is told apart from one that is refused`() {
        gitHub.install()
        gitHub.taken += "notes"
        assertEquals(Wished.Taken("notes"), repositories.make(mine, "notes"))
        gitHub.instead = { if (it.method == "POST") FakeGitHub.answer(422, noName) else null }
        assertEquals(Wished.NoName("notes"), repositories.make(mine, "notes"))
        gitHub.instead = { null }
        assertNull("nothing is left to settle", connection.now().wish)

        for (good in listOf("a", "campuslife-backup", "a.b_c-9", "x".repeat(100))) assertTrue(good, Repositories.isName(good))
        for (bad in listOf("", " ", "a b", "한글", "a/b", ".", "..", "a.git", "x".repeat(101), "a\n")) assertFalse(bad, Repositories.isName(bad))
    }

    @Test
    fun `what is asked for is on the disk before GitHub is asked, and GitHub keeps its mark where people can read beside it`() {
        gitHub.install()
        var before: Wish? = null
        gitHub.instead = { null.also { _ -> if (it.method == "POST") before = rig.process().now().wish } }

        repositories.make(mine, "campuslife-backup")

        assertEquals(mine.id to "campuslife-backup", before!!.account to before!!.name)
        val description = gitHub.own.single().description!!
        assertTrue(description, description.endsWith(before!!.mark) && description.contains("CampusLife"))
        assertNull(rig.process().now().wish)
    }

    @Test
    fun `a lost answer is looked up, and the repository that was made is chosen at once`() {
        gitHub.install()
        loseAnswersOnMaking()

        val wished = repositories.make(mine, "campuslife-backup") as Wished.Ours

        assertFalse("the user asked for it just now", wished.late)
        assertEquals(gitHub.own.single().id, connection.now().chosen?.repository?.id)
        assertTrue(connection.now().chosen!!.repository.made)
        assertNull(connection.now().wish)
    }

    @Test
    fun `a wish that GitHub says nothing of is settled by the next process, without a second repository`() {
        gitHub.install()
        sayNothingAfterMaking()
        assertEquals(Wished.Unknown("campuslife-backup"), repositories.make(mine, "campuslife-backup"))
        assertEquals("nor is another name sent", Wished.Unknown("campuslife-backup"), repositories.make(mine, "other"))
        gitHub.instead = { null }

        val next = Repositories(rig.process())
        val settled = next.settle(mine) as Wished.Ours

        assertTrue(settled.late)
        assertEquals(gitHub.own.single().id, rig.process().now().chosen?.repository?.id)
        assertNull("once", next.settle(mine))
    }

    @Test
    fun `a wish that never arrived is asked for again under the same mark`() {
        gitHub.install()
        val marks = mutableListOf<String>()
        gitHub.instead = { ask ->
            if (ask.method == "POST") {
                marks += connection.now().wish!!.mark
                if (marks.size == 1) throw GitHubTrouble.Offline()
            }
            null
        }
        assertThrows("nothing was made, and why", GitHubTrouble.Offline::class.java) { repositories.make(mine, "campuslife-backup") }

        assertNull(Repositories(rig.process()).settle(mine))
        assertTrue(repositories.make(mine, "campuslife-backup") is Wished.Ours)

        assertEquals("the first can still arrive", 1, marks.toSet().size)
        assertEquals(2, marks.size)
    }

    @Test
    fun `a limit does not take the mark from a wish that may still arrive`() {
        gitHub.install()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        assertThrows(GitHubTrouble.Offline::class.java) { repositories.make(mine, "campuslife-backup") }
        val wish = connection.now().wish!!

        for (trouble in listOf(GitHubTrouble.Limited(60), GitHubTrouble.Unreached())) {
            gitHub.instead = { if (it.method == "POST") throw trouble else null }
            assertThrows(trouble::class.java) { repositories.make(mine, "campuslife-backup") }
            assertEquals(wish, connection.now().wish)
        }
    }

    @Test
    fun `a wish that GitHub turned away, or never heard of, is none`() {
        gitHub.install()
        for (trouble in listOf(GitHubTrouble.Limited(60), GitHubTrouble.Unreached())) {
            gitHub.instead = { if (it.method == "POST") throw trouble else null }
            assertThrows(trouble::class.java) { repositories.make(mine, "campuslife-backup") }
            assertNull(connection.now().wish)
        }
        gitHub.revokeAll()
        gitHub.instead = { null }
        assertThrows(GitHubTrouble.Ended::class.java) { repositories.make(mine, "campuslife-backup") }
        assertEquals(Connection.MustRenew(null, loose = false), connection.now())
    }

    @Test
    fun `one that GitHub has and does not show is called hidden, and taken as soon as it shows`() {
        gitHub.install()
        loseAnswersOnMaking()
        gitHub.instead = { if (it.url.text.endsWith("/$me/campuslife-backup")) FakeGitHub.answer(404, FakeGitHub.message("Not Found")) else null }
        assertThrows(GitHubTrouble.Offline::class.java) { repositories.make(mine, "campuslife-backup") }

        assertEquals(Wished.Hidden("campuslife-backup"), repositories.make(mine, "campuslife-backup"))
        gitHub.instead = { null }

        assertTrue((repositories.settle(mine) as Wished.Ours).late)
        assertEquals(1, gitHub.own.size)
    }

    /** The user renames it at GitHub, where it was made, before the app has heard of it. GitHub sends the old name on to it. */
    @Test
    fun `one that was made and is called otherwise by now is found, and not made again`() {
        gitHub.install()
        sayNothingAfterMaking()
        repositories.make(mine, "campuslife-backup")
        gitHub.instead = { null }
        gitHub.own.single().name = "renamed"

        assertTrue(repositories.make(mine, "campuslife-backup") is Wished.Ours)

        assertEquals("$me/renamed", gitHub.own.single().fullName)
        assertEquals("$me/renamed", connection.now().chosen?.repository?.name)
    }

    @Test
    fun `another repository by the name of the wish is not taken for it`() {
        gitHub.install()
        gitHub.instead = { if (it.method == "POST") throw GitHubTrouble.Offline() else null }
        assertThrows(GitHubTrouble.Offline::class.java) { repositories.make(mine, "campuslife-backup") }
        gitHub.instead = { null }
        val other = gitHub.repo("campuslife-backup").apply { description = "CampusLife 앱이 백업을 두려고 만든 저장소입니다. 앱이 알아보는 표시:" }
        gitHub.install(other)

        assertEquals(Wished.Taken("campuslife-backup"), repositories.settle(mine))

        assertTrue(connection.now() == Connection.Unchosen(connection.now().tokens!!))
        // One that is given away with the mark on it is not the account's own any more.
        sayNothingAfterMaking()
        repositories.make(mine, "mine")
        gitHub.instead = { null }
        gitHub.own.single { it.name == "mine" }.owner = gitHub.account()
        assertEquals(Wished.Taken("mine"), repositories.settle(mine))
        assertNull(connection.now().chosen)
    }

    @Test
    fun `a wish is the account's that asked for it`() {
        gitHub.install()
        sayNothingAfterMaking()
        repositories.make(mine, "campuslife-backup")
        gitHub.instead = { null }
        val first = gitHub.user

        gitHub.user = gitHub.account()
        assertNull(repositories.settle(mine))

        gitHub.user = first
        assertTrue(repositories.settle(mine) is Wished.Ours)
    }

    @Test
    fun `a wish whose repository cannot be used any more is settled, and not chosen`() {
        gitHub.install()
        sayNothingAfterMaking()
        repositories.make(mine, "campuslife-backup")
        gitHub.instead = { null }
        gitHub.own.single().visibility = "public"

        assertEquals(Wished.Ours(Choice.Refused(gitHub.own.single().id, gitHub.own.single().fullName, Unfit.PUBLIC), late = true), repositories.settle(mine))

        assertNull(connection.now().wish)
        assertNull(connection.now().chosen)
    }

    @Test
    fun `choosing another repository gives the wish up, and choosing the one that was made knows it by the mark`() {
        val notes = gitHub.repo()
        gitHub.install(notes)
        sayNothingAfterMaking()
        repositories.make(mine, "campuslife-backup")
        gitHub.instead = { null }
        val made = gitHub.own.single { it.name == "campuslife-backup" }

        assertTrue((repositories.choose(me, made.id) as Choice.Made).chosen.repository.made)
        assertNull(connection.now().wish)

        sayNothingAfterMaking()
        repositories.make(mine, "second")
        gitHub.instead = { throw GitHubTrouble.Offline() }
        assertThrows(GitHubTrouble.Offline::class.java) { repositories.choose(me, notes.id) }
        assertNull("the user's last word, whatever comes of it", connection.now().wish)
        gitHub.instead = { null }
        assertFalse((repositories.choose(me, notes.id) as Choice.Made).chosen.repository.made)
        assertNull(connection.now().wish)
    }

    @Test
    fun `an approval that ended while a wish was looked up is said, and the wish stays`() {
        gitHub.install()
        gitHub.onTheWayBack = {
            if (it.method == "POST" && it.url.text.endsWith("/user/repos")) {
                gitHub.revokeAll()
                throw GitHubTrouble.Offline()
            }
        }

        assertThrows(GitHubTrouble.Ended::class.java) { repositories.make(mine, "campuslife-backup") }
        gitHub.onTheWayBack = {}

        rig.approved(connection)
        assertTrue(repositories.settle(mine) is Wished.Ours)
        assertEquals(1, gitHub.own.size)
    }

    @Test
    fun `the name to offer is the first that no repository of the account has in the list`() {
        fun reachOf(vararg names: String) = Reach(Account(1, "Me"), names.map { Found(1, 1, it, null) }, installed = true, makes = true, narrow = null, more = false, unread = false)
        assertEquals("campuslife-backup", reachOf("them/campuslife-backup").free("campuslife-backup"))
        assertEquals("campuslife-backup-3", reachOf("me/CampusLife-Backup", "me/campuslife-backup-2").free("campuslife-backup"))
    }

    @Test
    fun `the one function before an upload says whether it may be written to, each time anew`() {
        val repo = chosenRepo()
        assertEquals(Standing.Fit(connection.now().chosen!!, repo.branch), repositories.standing())

        fun refused(why: Unfit, change: () -> Unit, back: () -> Unit) {
            change()
            assertEquals(why, (repositories.standing() as Standing.Refused).why)
            back()
            assertTrue(repositories.standing() is Standing.Fit)
        }
        refused(Unfit.PUBLIC, { repo.visibility = "public" }, { repo.visibility = "private" })
        refused(Unfit.INTERNAL, { repo.visibility = "internal" }, { repo.visibility = "private" })
        refused(Unfit.ARCHIVED, { repo.archived = true }, { repo.archived = false })
        refused(Unfit.DISABLED, { repo.disabled = true }, { repo.disabled = false })
        refused(Unfit.READ_ONLY, { repo.push = false }, { repo.push = true })
        refused(Unfit.TRANSFERRED, { repo.owner = gitHub.account() }, { repo.owner = gitHub.user })
        refused(Unfit.GONE, { gitHub.installations.single().repositories.clear() }, { gitHub.installations.single().repositories += repo })
    }

    @Test
    fun `a renamed repository is the same one, under its new name`() {
        val repo = chosenRepo()
        repo.name = FakeGitHub.word("renamed")

        val standing = repositories.standing() as Standing.Fit

        assertEquals(repo.fullName, standing.chosen.repository.name)
        assertEquals(repo.fullName, rig.process().now().chosen?.repository?.name)
    }

    @Test
    fun `no answer, or one that is no repository, is no yes`() {
        val repo = chosenRepo()
        for (said in listOf("{}", "[]", "no")) {
            gitHub.instead = { Answer(200, emptyMap(), said.encodeToByteArray()) }
            assertThrows(said, GitHubTrouble.Strange::class.java) { repositories.standing() }
        }
        gitHub.instead = { throw GitHubTrouble.Offline() }
        assertThrows(GitHubTrouble.Offline::class.java) { repositories.standing() }
        gitHub.instead = { null }
        connection.disconnect()
        assertThrows(GitHubTrouble.Ended::class.java) { repositories.standing() }
    }

    /** Of `permissions` and `visibility` the schema of "Get a repository" does not say that they are always there; the others it marks as required. */
    @Test
    fun `a repository GitHub says too little of is not fit`() {
        val repo = chosenRepo()
        val whole = FakeGitHub.repoJson(repo)
        fun standingOf(said: JsonObject): Standing {
            gitHub.instead = { FakeGitHub.answer(200, said) }
            return repositories.standing()
        }
        for (name in listOf("private", "archived", "disabled", "permissions")) {
            assertEquals(name, Unfit.UNSAID, (standingOf(JsonObject(whole - name)) as Standing.Refused).why)
            assertEquals(name, Unfit.UNSAID, (standingOf(JsonObject(whole + (name to JsonPrimitive("yes")))) as Standing.Refused).why)
        }
        assertEquals(Unfit.UNSAID, (standingOf(JsonObject(whole + ("permissions" to JsonObject(emptyMap())))) as Standing.Refused).why)
        assertEquals(Unfit.UNSAID, (standingOf(JsonObject(whole + ("visibility" to JsonPrimitive("some-new-word")))) as Standing.Refused).why)
        assertTrue(standingOf(JsonObject(whole - "visibility")) is Standing.Fit)
    }

    @Test
    fun `an answer about another repository is no answer`() {
        val repo = chosenRepo()
        val other = gitHub.repo()
        gitHub.instead = { if (it.url.text.endsWith("/${repo.id}")) FakeGitHub.answer(200, FakeGitHub.repoJson(other)) else null }

        assertThrows(GitHubTrouble.Strange::class.java) { repositories.standing() }
        assertThrows(GitHubTrouble.Strange::class.java) { repositories.choose(me, repo.id) }
    }

    @Test
    fun `a list as long as is read says that there are more`() {
        gitHub.install(*Array(1000) { gitHub.repo("r%04d".format(it)) })

        assertEquals(1000 to true, repositories.reach().let { it.repositories.size to it.more })
    }

    @Test
    fun `one installation that GitHub refuses to list does not hide the others`() {
        val org = gitHub.account()
        val mine = gitHub.repo()
        gitHub.install(mine)
        gitHub.install(gitHub.repo(owner = org), account = org)
        val theirs = gitHub.installations.last().id
        for (status in listOf(403, 404)) {
            gitHub.instead = { if ("/$theirs/" in it.url.text) FakeGitHub.answer(status, FakeGitHub.message("no")) else null }
            assertEquals(listOf(mine.id) to true, repositories.reach().let { reach -> reach.repositories.map { it.id } to reach.unread })
        }
        gitHub.instead = { if ("/$theirs/" in it.url.text) throw GitHubTrouble.Offline() else null }
        assertThrows(GitHubTrouble.Offline::class.java) { repositories.reach() }
    }

    @Test
    fun `contents that cannot be read are not an empty repository`() {
        val repo = gitHub.repo(files = arrayOf("diary.md"))
        gitHub.install(repo)
        gitHub.instead = { if ("/contents" in it.url.text) FakeGitHub.answer(200, JsonObject(emptyMap())) else null }

        assertThrows(GitHubTrouble.Strange::class.java) { repositories.choose(me, repo.id) }

        assertNull(connection.now().chosen)
    }

    @Test
    fun `a folder by the name of a new repository's file holds other things`() {
        for (file in listOf("license/scan-1.pdf", "readme/diary.md", ".gitignore/a")) {
            val repo = gitHub.repo(files = arrayOf(file))
            gitHub.install(repo)
            assertTrue(file, repositories.choose(me, repo.id) is Choice.HoldsOther)
        }
    }

    /** A worker asks as the user chooses another one. */
    @Test
    fun `asking how it stands does not undo a choice made meanwhile, and answers for that one`() {
        val first = chosenRepo()
        gitHub.chosen = null
        val second = gitHub.repo()
        gitHub.install(second)
        first.name = FakeGitHub.word("renamed")
        var changed = false
        gitHub.onTheWayBack = {
            if (!changed) {
                changed = true
                repositories.choose(me, second.id)
            }
        }

        val standing = repositories.standing() as Standing.Fit

        assertEquals(second.id to second.fullName, standing.chosen.repository.let { it.id to it.name })
        assertEquals(standing.chosen, connection.now().chosen)
    }

    @Test
    fun `the new name of one is not put on another chosen meanwhile, where GitHub says no more`() {
        val first = chosenRepo()
        gitHub.chosen = null
        val second = gitHub.repo()
        gitHub.install(second)
        first.name = FakeGitHub.word("renamed")
        gitHub.onTheWayBack = {
            gitHub.onTheWayBack = {}
            repositories.choose(me, second.id)
            gitHub.instead = { throw GitHubTrouble.Offline() }
        }

        assertThrows(GitHubTrouble.Offline::class.java) { repositories.standing() }

        assertEquals(second.id to second.fullName, connection.now().chosen!!.repository.let { it.id to it.name })
    }

    @Test
    fun `a renewal with another account is shown as that account's`() {
        val repo = chosenRepo()
        gitHub.revokeAll()
        rig.approved(connection.also { assertThrows(GitHubTrouble.Ended::class.java) { repositories.standing() } })
        assertNull("not the name of the approval before", connection.now().chosen?.account)

        connection.account()

        assertEquals(me, connection.now().chosen?.account)
        assertEquals(repo.id, connection.now().chosen?.repository?.id)
        assertNotNull(rig.process().now().tokens)
    }

    /** GitHub makes what it is asked for, and the answer is lost; the next request is answered. */
    private fun loseAnswersOnMaking() {
        gitHub.onTheWayBack = { if (it.method == "POST" && it.url.text.endsWith("/user/repos") && gitHub.own.isNotEmpty()) throw GitHubTrouble.Offline().also { gitHub.onTheWayBack = {} } }
    }

    /** GitHub makes what it is asked for next, and says nothing from then on. */
    private fun sayNothingAfterMaking() {
        gitHub.onTheWayBack = {
            if (it.method == "POST") {
                gitHub.onTheWayBack = {}
                gitHub.instead = { throw GitHubTrouble.Offline() }
                throw GitHubTrouble.Offline()
            }
        }
    }

    private val noName = Json.parseToJsonElement("""{"message":"Validation Failed","errors":[{"resource":"Repository","code":"invalid","field":"name"}]}""")

    private fun chosenRepo(): FakeGitHub.Repo {
        val repo = gitHub.repo()
        gitHub.install(repo)
        repositories.choose(me, repo.id)
        gitHub.chosen = repo.id
        return repo
    }
}
