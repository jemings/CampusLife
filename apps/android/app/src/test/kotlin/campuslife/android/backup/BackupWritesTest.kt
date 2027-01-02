package campuslife.android.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Ask
import campuslife.android.github.FakeGit
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitDatabase
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Repositories
import campuslife.android.github.Unfit
import campuslife.android.github.chosen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Nothing is written but on GitHub's word, right before, that the repository may be written to (D56, D58). [FakeGitHub] judges that too. */
@RunWith(AndroidJUnit4::class)
class BackupWritesTest {
    @get:Rule
    val gitHub = FakeGitHub()

    @get:Rule
    val folder = TemporaryFolder()

    /** What a run meets: [before] it, and what GitHub answers at [instead] of its own, once [other] people do something at a request. */
    private class Scenario(val before: BackupRig.() -> Unit, val other: BackupRig.(Ask) -> Unit = {}, val instead: (Ask) -> Unit = {})

    private fun BackupRig.some(count: Int, text: String = "synthetic") = repeat(count) { phone.write("relation", "r-$it", text) }

    private fun BackupRig.holds() = run { repo.files["README.md"] = "mine" }

    private val Ask.isTree get() = method == "POST" && url.text.endsWith("/git/trees")

    private fun cut(trouble: () -> Nothing) = { ask: Ask -> if (ask.isTree && ask.body!!.length > 2_000) trouble() }

    /** Every way a run of [BackupRunTest] goes, in rows enough for it. */
    private val scenarios: Map<String, Scenario> by lazy {
        mapOf(
            "an empty repository" to Scenario({ some(3) }),
            "beside what the user has" to Scenario({ holds(); some(3) }),
            "after a backup" to Scenario({
                some(5)
                made()
                phone.write("relation", "r-0", "changed")
                phone.delete("relation", "r-1")
            }),
            "three requests" to Scenario({ holds(); some(1_100) }),
            "what was begun" to Scenario({
                holds()
                some(1_100)
                var left = 2
                gitHub.onTheWayBack = { ask -> if (ask.isTree && left-- == 0) throw Error("the process died") }
                runCatching { run() }
                gitHub.onTheWayBack = {}
            }),
            "halves, as it is slow" to Scenario({ holds(); some(6, "x".repeat(600)) }, instead = cut { throw GitHubTrouble.Slow() }),
            "a row by itself, as it is cut off" to Scenario({ holds(); some(2); phone.write("item", "long", "y".repeat(3_000)) }, instead = cut { throw GitHubTrouble.Offline() }),
            "a row by itself, as GitHub fails" to Scenario({ holds(); phone.write("item", "long", "y".repeat(3_000)) }, instead = cut { throw GitHubTrouble.Down(502) }),
            "another commits in between" to Scenario({ holds(); some(3) }, other = { ask -> if (ask.method == "PATCH" && repo.files["README.md"] == "mine") repo.files["README.md"] = "theirs" }),
            "the branch is another in between" to Scenario(
                { holds(); some(3); repo.git.branchOff("other") },
                other = { ask -> if (ask.method == "POST" && ask.url.text.endsWith("/git/commits")) repo.branch = "other" },
            ),
            "another tree than was sent" to Scenario({
                some(3)
                made()
                val before = repo.git.treeOf(head)
                phone.write("relation", "r-0", "changed")
                repo.git.makesOf = { before }
            }),
            "a file in the way of a folder" to Scenario({
                some(3)
                made()
                repo.files.keys.removeAll { it.startsWith("campuslife/rows/relation/") }
                repo.files["campuslife/rows/relation"] = "a file"
            }),
            "a question that was answered" to Scenario({
                some(3)
                made()
                phone.epoch = "30000000-0000-4000-8000-000000000002"
                over = head
            }),
        ) + FakeGit.WRITES.associate { write ->
            "a conflict at $write" to Scenario({
                if (write != "PUT contents") holds()
                phone.write("item", "long", "y".repeat(3_000))
                var left = 1
                repo.git.conflicts = { it == write && left-- > 0 }
            }, instead = if (write == "POST blobs") cut { throw GitHubTrouble.Slow() } else { _ -> })
        }
    }

    /** The requests of a run of [scenario], in which the repository is made public as the request [at] comes. */
    private fun asked(scenario: Scenario, at: Int?): Pair<List<String>, BackupRun.End?> {
        // Every repository there was is kept by what is installed.
        gitHub.installations.clear()
        val rig = BackupRig(gitHub, folder.newFolder())
        scenario.before(rig)
        rig.asked()
        var count = 0
        gitHub.instead = { ask ->
            if (count++ == at) rig.repo.visibility = "public"
            scenario.other(rig, ask)
            scenario.instead(ask)
            null
        }
        val end = runCatching { rig.run() }.getOrElse { if (it is GitHubTrouble) null else throw it }
        gitHub.instead = { null }
        return rig.asked() to end
    }

    private fun writes(asked: List<String>) = asked.withIndex().filterNot { it.value.startsWith("GET ") }

    @Test
    fun `the question stands right before each write, whatever a run meets`() {
        val kinds = HashSet<String>()
        for ((name, scenario) in scenarios) {
            val (asked, _) = asked(scenario, at = null)
            val writes = writes(asked)
            assertTrue("$name writes: $asked", writes.size > 1)
            for ((at, write) in writes) assertEquals("$name: before $write of $asked", "GET /repositories/${gitHub.chosen}", asked[at - 1])
            kinds += writes.map { (_, write) -> write.substringBefore(' ') + " " + Regex("/(git/[a-z]+|contents)").find(write)!!.groupValues[1].removePrefix("git/") }
        }
        assertEquals(FakeGit.WRITES, kinds)
    }

    @Test
    fun `made public at any request, it gets nothing after that one`() {
        for ((name, scenario) in scenarios) {
            val count = asked(scenario, at = null).first.size
            for (at in 0 until count) {
                val (asked, _) = asked(scenario, at)
                assertEquals("$name, made public at request $at of $count: $asked", emptyList<Any>(), writes(asked).filter { it.index > at })
            }
        }
    }

    /** There is a 409 in GitHub's documentation for each of them, and it is no lack of permission. */
    @Test
    fun `a conflict has the repository looked at again, in the rounds there are`() {
        for (write in FakeGit.WRITES) {
            val (_, end) = asked(scenarios.getValue("a conflict at $write"), at = null)
            assertTrue("$write: $end", end is BackupRun.End.Made)
        }
        for (write in FakeGit.WRITES - "POST blobs") {
            val rig = BackupRig(gitHub, folder.newFolder())
            if (write != "PUT contents") rig.holds()
            rig.some(3)
            rig.repo.git.conflicts = { it == write }
            rig.asked()
            assertEquals(write, Halt.Passing.BUSY, rig.halted())
            assertEquals(write, 4, rig.asked().count { it.startsWith(write.substringBefore(' ')) && it.contains("/${write.substringAfter(' ')}") })
        }
    }

    @Test
    fun `one answer is good for one write, and for the repository and the branch it is about`() {
        val rig = BackupRig(gitHub, folder.root)
        rig.holds()
        val place = Repositories(rig.connection.held()).standing() as Repositories.Standing.Fit
        val git = GitDatabase(rig.connection.held(), place)
        val write = git.mayWrite()
        write.newBlob("synthetic".encodeToByteArray())
        assertThrows(IllegalStateException::class.java) { write.newBlob("synthetic".encodeToByteArray()) }

        rig.repo.branch = "another"
        assertEquals(null, assertThrows(GitDatabase.Changed::class.java) { git.mayWrite() }.why)
        rig.repo.branch = place.branch
        rig.repo.archived = true
        assertEquals(Unfit.ARCHIVED, assertThrows(GitDatabase.Changed::class.java) { git.mayWrite() }.why)
        rig.repo.archived = false
        git.mayWrite()

        val other = gitHub.repo().also { gitHub.install(it) }
        gitHub.chosen = null
        other.branch = place.branch
        Repositories(rig.connection.held()).choose("synthetic", other.id)
        assertEquals(null, assertThrows(GitDatabase.Changed::class.java) { git.mayWrite() }.why)
    }
}
