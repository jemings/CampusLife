package campuslife.android.github

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Repositories.Choice
import campuslife.android.github.Repositories.Standing
import campuslife.android.ui.TestClock
import java.io.File
import java.time.Instant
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

    @Before
    fun connect() {
        connection
        gitHub.asked.clear()
    }

    @Test
    fun `an account with the app installed nowhere shows none`() {
        assertEquals(Reach(me, emptyList(), installed = false, makes = false, narrow = null, more = false), repositories.reach())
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
            assertEquals(Choice.Refused(all.getValue(why).fullName, why), repositories.choose(me, all.getValue(why).id))
            assertEquals(Choice.Refused(all.getValue(why).fullName, why), repositories.choose(me, all.getValue(why).id, evenSo = true))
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

        assertEquals(Choice.Refused(repo.fullName, Unfit.PUBLIC), repositories.choose(me, repo.id))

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

        assertEquals(Choice.HoldsOther(Found(repo.id, gitHub.user.id, repo.fullName, null)), repositories.choose(me, repo.id))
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

        val made = repositories.make(me, "campuslife-backup") as Choice.Made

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
        assertTrue(assertThrows(GitHubTrouble.Invalid::class.java) { repositories.make(me, "notes") }.exists)

        for (good in listOf("a", "campuslife-backup", "a.b_c-9", "x".repeat(100))) assertTrue(good, Repositories.isName(good))
        for (bad in listOf("", " ", "a b", "한글", "a/b", ".", "..", "a.git", "x".repeat(101), "a\n")) assertFalse(bad, Repositories.isName(bad))
    }

    @Test
    fun `the one function before an upload says whether it may be written to, each time anew`() {
        val repo = chosenRepo()
        assertEquals(Standing.Fit(connection.now().chosen!!), repositories.standing())

        fun refused(why: Unfit, change: () -> Unit, back: () -> Unit) {
            change()
            assertEquals(Standing.Refused(why), repositories.standing())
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
    fun `no answer, or one that says nothing of who can read it, is no yes`() {
        val repo = chosenRepo()
        for (said in listOf("{}", "{\"id\":${repo.id},\"full_name\":\"a/b\",\"owner\":{\"id\":1}}", "{\"id\":${repo.id},\"private\":\"true\",\"full_name\":\"a/b\",\"owner\":{\"id\":1}}", "[]", "no")) {
            gitHub.instead = { Answer(200, emptyMap(), said.encodeToByteArray()) }
            assertThrows(said, GitHubTrouble.Strange::class.java) { repositories.standing() }
        }
        gitHub.instead = { throw GitHubTrouble.Offline() }
        assertThrows(GitHubTrouble.Offline::class.java) { repositories.standing() }
        gitHub.instead = { null }
        connection.disconnect()
        assertThrows(GitHubTrouble.Ended::class.java) { repositories.standing() }
    }

    @Test
    fun `a renewal with another account is shown as that account's`() {
        val repo = chosenRepo()
        connection.choose(Chosen("someone-before", connection.now().chosen!!.repository))

        repositories.recheckAccount()

        assertEquals(me, connection.now().chosen?.account)
        assertEquals(repo.id, connection.now().chosen?.repository?.id)
        assertNotNull(rig.process().now().tokens)
    }

    private fun chosenRepo(): FakeGitHub.Repo {
        val repo = gitHub.repo()
        gitHub.install(repo)
        repositories.choose(me, repo.id)
        gitHub.chosen = repo.id
        return repo
    }
}
