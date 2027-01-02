package campuslife.android.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Ask
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Unfit
import campuslife.owner.Question
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** One backup of the rows, against GitHub as it documents itself (#312, D54, D58). */
@RunWith(AndroidJUnit4::class)
class BackupRunTest {
    @get:Rule
    val gitHub = FakeGitHub()

    @get:Rule
    val folder = TemporaryFolder()

    private val rig by lazy { BackupRig(gitHub, folder.root) }

    private fun some(count: Int = 3) = repeat(count) { rig.phone.write(listOf("item", "relation", "capture")[it % 3], "id-$it") }

    private fun manifest(commit: String = rig.head) = Json.parseToJsonElement(rig.repo.git.filesOf(commit).getValue("campuslife/backup.json")).jsonObject

    @Test
    fun `the rows go into a repository that has nothing, and beside what the user has in one`() {
        some()
        assertEquals(3, rig.made().rows)
        assertEquals(rig.rows(), rig.rowsOf(rig.head))

        val other = BackupRig(gitHub, folder.newFolder())
        other.repo.files += mapOf("README.md" to "mine", "diary/2026.md" to "mine too", "campuslife/README.md" to "theirs", "campuslife.txt" to "mine")
        val before = other.repo.files.toMap()
        other.phone.write("item", "a")
        val backup = other.made()
        assertEquals(before, other.repo.files.filterKeys { it in before })
        assertEquals(before.size + 2, other.repo.files.size)
        assertEquals(Backup(other.head, "2026-03-02T00:00:00.000Z", 1, 1, other.phone.epoch), backup)
    }

    @Test
    fun `a backup follows the last, and sends only what is other`() {
        some(9)
        val first = rig.made()
        rig.phone.write("item", "id-0", "changed")
        rig.phone.delete("relation", "id-1")
        rig.phone.write("item", "new")
        rig.asked()
        val bodies = mutableListOf<String>()
        gitHub.instead = { ask -> if (ask.url.text.endsWith("/git/trees")) bodies += ask.text(); null }

        val second = rig.made()

        assertEquals(listOf(second.commit, first.commit), rig.repo.git.history().take(2))
        assertEquals(rig.rows(), rig.rowsOf(second.commit))
        assertEquals(4, Json.parseToJsonElement(bodies.single()).jsonObject.getValue("tree").let { it as kotlinx.serialization.json.JsonArray }.size)
        assertEquals(12L, manifest().getValue("change_seq").jsonPrimitive.content.toLong())
    }

    @Test
    fun `rows that are as they were send nothing`() {
        some()
        val backup = rig.made()
        rig.asked()

        assertEquals(backup, rig.made().copy(at = backup.at))

        assertEquals(6, rig.asked().also { asked -> assertTrue("$asked", asked.all { it.startsWith("GET ") }) }.size)
        assertEquals(2, rig.repo.git.history().size)
    }

    /**
     * After each request of a backup in turn the process dies, the request not having come through or its answer lost: the
     * repository has the last backup or the new one, whole, and the next try makes the new one without asking the user anything.
     */
    @Test
    fun `death at any request leaves a whole backup, and the next try goes on`() {
        for (empty in listOf(true, false)) for (lost in listOf(true, false)) for (trouble in listOf(Dies(), GitHubTrouble.Unreached(), GitHubTrouble.Offline(), GitHubTrouble.Down(502))) {
            var at = 0
            while (true) {
                // There are hundreds of them, each with every version of 700 rows, in the memory all tests share.
                gitHub.installations.clear()
                val rig = BackupRig(gitHub, folder.newFolder())
                if (!empty) {
                    repeat(3) { rig.phone.write("item", "id-$it") }
                    rig.made()
                }
                val last = if (empty) null else rig.head
                rig.phone.write("item", "id-1", "changed")
                rig.phone.delete("item", "id-2")
                // More than one request holds.
                repeat(700) { rig.phone.write("relation", "r-$it") }
                rig.asked()
                var left = at
                val fails = { _: Ask -> if (left-- <= 0) throw trouble else Unit }
                if (lost) gitHub.onTheWayBack = fails else gitHub.instead = { fails(it); null }
                val what = "$trouble ${if (lost) "after" else "before"} request $at, $empty"
                val ended = runCatching { rig.run() }
                gitHub.onTheWayBack = {}
                gitHub.instead = { null }
                if (left >= 0) {
                    assertTrue("$what of ${rig.asked().size}", ended.getOrThrow() is BackupRun.End.Made && at > 10)
                    break
                }
                assertTrue("$what: ${ended.getOrNull()}", ended.exceptionOrNull() === trouble || ended.getOrNull() == BackupRun.End.Halted(Halt.Passing.BUSY))
                val head = rig.repo.git.history().firstOrNull()
                if (head != last && rig.repo.files.keys != setOf("campuslife/README.md")) assertEquals(what, rig.rows(), rig.rowsOf(head!!))

                rig.made()

                assertEquals(what, rig.rows(), rig.rowsOf(rig.head))
                val made = rig.repo.git.history().count { "campuslife/backup.json" in rig.repo.git.filesOf(it) }
                assertEquals("$what: one commit for one backup", if (empty) 1 else 2, made)
                at++
            }
        }
    }

    private class Dies : Error("the process died")

    @Test
    fun `a try that goes on sends nothing twice, and begins anew where GitHub let go of what was made`() {
        repeat(1_200) { rig.phone.write("relation", "r-$it") }
        rig.repo.files["README.md"] = "mine"
        fun trees() = rig.asked().count { it == "POST /repositories/${rig.repo.id}/git/trees" }
        fun dieAfter(count: Int) {
            var made = 0
            gitHub.onTheWayBack = { ask -> if (ask.url.text.endsWith("/git/trees") && ++made > count) throw Dies() }
            assertThrows(Dies::class.java) { rig.run() }
            gitHub.onTheWayBack = {}
        }
        dieAfter(2)
        assertEquals(3, trees())
        rig.made()
        assertEquals("only the third part", 1, trees())

        repeat(1_200) { rig.phone.write("relation", "r-$it", "again") }
        dieAfter(1)
        rig.repo.git.collectGarbage()
        trees()
        rig.made()
        assertEquals(3, trees())
        assertEquals(rig.rows(), rig.rowsOf(rig.head))
    }

    /** What came into the repository between two tries is the user's, whatever was made before it came. */
    @Test
    fun `what was made before is not gone on with once another has committed`() {
        some(600)
        rig.repo.files["README.md"] = "mine"
        var made = 0
        gitHub.onTheWayBack = { ask -> if (ask.url.text.endsWith("/git/trees") && ++made > 1) throw Dies() }
        assertThrows(Dies::class.java) { rig.run() }
        gitHub.onTheWayBack = {}
        rig.repo.files["README.md"] = "changed"

        rig.made()

        assertEquals("changed", rig.repo.files["README.md"])
        assertEquals(rig.rows(), rig.rowsOf(rig.head))
    }

    @Test
    fun `a commit that comes in between stays, and the backup follows it`() {
        some()
        rig.repo.files["README.md"] = "mine"
        var comes = true
        gitHub.instead = { ask -> if (ask.method == "PATCH" && comes) { comes = false; rig.repo.files["README.md"] = "theirs" }; null }

        rig.made()

        assertEquals("theirs", rig.repo.files["README.md"])
        assertEquals(3, rig.repo.git.history().size)

        rig.phone.write("item", "more")
        var times = 0
        gitHub.instead = { ask -> if (ask.method == "PATCH") rig.repo.files["README.md"] = "theirs ${times++}"; null }
        assertEquals(Halt.Passing.BUSY, rig.halted())
        assertEquals(4, times)
    }

    /** The parent is the commit that was looked at: with any other, what came after it would go without a word. */
    @Test
    fun `a commit that comes before any request stays`() {
        rig.repo.files["README.md"] = "mine"
        some()
        rig.made()
        var at = 0
        do {
            rig.phone.write("item", "id-0", "changed $at")
            rig.asked()
            var left = at
            gitHub.instead = { if (left-- == 0) rig.repo.files["README.md"] = "theirs $at"; null }

            rig.made()

            gitHub.instead = { null }
            if (left < 0) assertEquals("before request $at", "theirs $at", rig.repo.files["README.md"])
            assertEquals("before request $at", rig.rows(), rig.rowsOf(rig.head))
            at++
        } while (left < 0)
        assertTrue("$at", at > 10)
    }

    @Test
    fun `a branch that takes no commit is told from one that moved`() {
        some()
        rig.repo.files["README.md"] = "mine"
        gitHub.instead = { ask -> if (ask.method == "PATCH") FakeGitHub.answer(422, FakeGitHub.message("Repository rule violations found")) else null }

        assertEquals(Halt.Stopped.BRANCH_REFUSES, rig.halted())
        assertEquals(1, rig.repo.git.history().size)
    }

    /** What the phone computed is the proof: a tree that is another is never committed. */
    @Test
    fun `a tree that is not what was sent is made once more and then never committed`() {
        some()
        rig.made()
        val before = rig.head
        val beforeTree = rig.repo.git.treeOf(before)
        rig.phone.write("item", "id-0", "changed")
        rig.repo.git.makesOf = { beforeTree }
        rig.asked()

        assertEquals(Halt.Stopped.MADE_OTHERWISE, rig.halted())

        val writes = rig.writes()
        assertEquals(2, writes.count { it.endsWith("/git/trees") })
        assertFalse("$writes", writes.any { it.endsWith("/git/commits") || it.startsWith("PATCH") })
        assertEquals(before, rig.head)
        rig.repo.git.makesOf = { it }
        rig.made()
        assertEquals(rig.rows(), rig.rowsOf(rig.head))
    }

    /** The rows are right, and what the user has beside them is not: that is no backup either. */
    @Test
    fun `a tree without what the user has in the repository is never committed`() {
        some()
        rig.repo.files["README.md"] = "mine"
        rig.repo.files["notes/a.md"] = "mine too"
        rig.repo.git.makesOf = { rig.repo.git.without(it, "notes") }

        assertEquals(Halt.Stopped.MADE_OTHERWISE, rig.halted())

        assertEquals(setOf("README.md", "notes/a.md"), rig.repo.files.keys)
    }

    @Test
    fun `a try after one that was made otherwise begins anew`() {
        rig.phone.write("item", "a")
        rig.repo.files["notes/a.md"] = "mine too"
        rig.repo.git.makesOf = { rig.repo.git.without(it, "notes") }
        assertEquals(Halt.Stopped.MADE_OTHERWISE, rig.halted())
        assertNull("nothing is kept of it", rig.partial)
        rig.repo.git.makesOf = { it }
        rig.made()
        assertEquals("mine too", rig.repo.files["notes/a.md"])
    }

    /** What is read or kept is known by its content: another file under its name is no file of ours. */
    @Test
    fun `a file that is not the one asked for or sent ends the run`() {
        rig.phone.write("relation", "long", "y".repeat(3_000))
        rig.repo.files["README.md"] = "mine"
        gitHub.instead = { ask ->
            when {
                ask.url.text.endsWith("/git/trees") && ask.body!!.length > 2_000 -> throw GitHubTrouble.Slow()
                ask.method == "POST" && ask.url.text.endsWith("/git/blobs") -> FakeGitHub.answer(201, buildJsonObject { put("sha", "0".repeat(40)) })
                else -> null
            }
        }
        assertThrows(GitHubTrouble.Strange::class.java) { rig.run() }
        assertEquals(1, rig.repo.git.history().size)

        gitHub.instead = { null }
        rig.made()
        rig.phone.write("item", "more")
        val text = rig.repo.files.getValue("campuslife/backup.json").replace("\"change_seq\":1", "\"change_seq\":0")
        gitHub.instead = { ask ->
            if (ask.method != "GET" || "/git/blobs/" !in ask.url.text) null else FakeGitHub.answer(200, buildJsonObject {
                put("encoding", "base64")
                put("content", Base64.getEncoder().encodeToString(text.encodeToByteArray()))
            })
        }
        rig.asked()
        assertThrows(GitHubTrouble.Strange::class.java) { rig.run() }
        assertEquals(emptyList<String>(), rig.writes())
    }

    /** Of a backup it is said that there is none only while that is known (D58). */
    @Test
    fun `whether the repository holds a backup is told as far as it is known`() {
        rig.phone.write("item", "a")
        gitHub.instead = { throw GitHubTrouble.Unreached() }
        assertThrows(GitHubTrouble.Unreached::class.java) { rig.run() }
        assertNull("it was not looked into", rig.holdsNone)
        gitHub.instead = { ask -> if (ask.method == "PUT") throw GitHubTrouble.Offline() else null }
        assertThrows(GitHubTrouble.Offline::class.java) { rig.run() }
        assertNull("that it was empty is known only once the first commit is there", rig.holdsNone)
        gitHub.instead = { ask -> if (ask.method == "PATCH") FakeGitHub.answer(422, FakeGitHub.message("synthetic")) else null }
        assertEquals(Halt.Stopped.BRANCH_REFUSES, rig.halted())
        assertEquals("GitHub did not take it", true, rig.holdsNone)
        gitHub.instead = { null }
        gitHub.onTheWayBack = { ask -> if (ask.method == "PATCH") throw GitHubTrouble.Offline() }
        assertThrows(GitHubTrouble.Offline::class.java) { rig.run() }
        assertEquals("the answer to the last request was lost, and it is there", false, rig.holdsNone)
        gitHub.onTheWayBack = {}
        rig.phone.epoch = "30000000-0000-4000-8000-000000000002"
        rig.holdsNone = null
        rig.halted()
        assertEquals("another phone's", false, rig.holdsNone)

        rig.repo.files.clear()
        rig.repo.files["campuslife"] = "mine"
        assertEquals(Halt.Stopped.IN_THE_WAY, rig.halted())
        assertEquals(true, rig.holdsNone)
    }

    /** GitHub answers 409 of a repository that is being changed too, and 404 of one it cannot show just now. */
    @Test
    fun `a branch that cannot be read is not taken for a repository without a backup`() {
        rig.phone.write("item", "a")
        rig.made()
        for (status in listOf(409, 404)) {
            rig.holdsNone = null
            gitHub.instead = { ask -> if (ask.method == "GET" && "/git/ref/" in ask.url.text) FakeGitHub.answer(status, FakeGitHub.message("synthetic")) else null }
            assertEquals(Halt.Passing.BUSY, rig.halted())
            assertNull("$status", rig.holdsNone)
        }
    }

    @Test
    fun `a repository is known to hold no backup once its first commit is the app's`() {
        rig.phone.write("item", "a")
        gitHub.instead = { ask -> if (ask.method == "POST") throw GitHubTrouble.Offline() else null }
        assertThrows(GitHubTrouble.Offline::class.java) { rig.run() }
        assertEquals(true, rig.holdsNone)
    }

    /** GitHub applied what comes before what goes, say: the second time they are two requests. */
    @Test
    fun `what goes is sent by itself the second time`() {
        some()
        rig.made()
        rig.repo.files["campuslife/rows/item/notes.txt"] = "not a row"
        val bodies = mutableListOf<List<String>>()
        gitHub.instead = { ask ->
            if (!ask.url.text.endsWith("/git/trees")) null else {
                bodies += (Json.parseToJsonElement(ask.text()).jsonObject.getValue("tree") as JsonArray).map { it.jsonObject.getValue("path").jsonPrimitive.content }
                if (bodies.size == 1) FakeGitHub.answer(422, FakeGitHub.message("synthetic")) else null
            }
        }

        rig.made()

        val gone = "campuslife/rows/item/notes.txt"
        assertEquals(listOf(listOf(gone, "campuslife/backup.json"), listOf(gone), listOf("campuslife/backup.json")), bodies)
        assertFalse(gone in rig.repo.files)
    }

    @Test
    fun `a file where a folder is to be goes before the rows come`() {
        rig.phone.write("item", "a")
        rig.phone.write("relation", "b")
        rig.made()
        val row = rig.repo.files.keys.first { it.startsWith("campuslife/rows/item/") }
        rig.repo.files.remove(row)
        rig.repo.files["campuslife/rows/item"] = "a file"

        rig.made()

        assertEquals(rig.rows(), rig.rowsOf(rig.head))
    }

    @Test
    fun `what is too long for the connection goes in halves, and a row that is by itself`() {
        repeat(40) { rig.phone.write("relation", "r-$it", "x".repeat(2_000)) }
        rig.phone.write("relation", "long", "y".repeat(300_000))
        rig.repo.files["README.md"] = "mine"
        for (trouble in listOf({ throw GitHubTrouble.Slow() }, { throw GitHubTrouble.Offline() }, { FakeGitHub.answer(502, FakeGitHub.message("synthetic")) }, { FakeGitHub.answer(413, FakeGitHub.message("synthetic")) })) {
            rig.asked()
            gitHub.instead = { ask -> if (ask.url.text.endsWith("/git/trees") && ask.body!!.length > 20_000) trouble() else null }

            rig.made()

            val writes = rig.writes()
            assertEquals(1, writes.count { it.endsWith("/git/blobs") })
            assertTrue("$writes", writes.size < 40)
            assertEquals(rig.rows(), rig.rowsOf(rig.head))
            repeat(40) { rig.phone.write("relation", "r-$it", "z$it".repeat(700 + rig.phone.seq.toInt() % 90)) }
            rig.phone.write("relation", "long", "y${rig.phone.seq}".repeat(60_000))
        }
        gitHub.instead = { ask -> if (ask.method == "POST") throw GitHubTrouble.Slow() else null }
        rig.asked()
        assertThrows(GitHubTrouble.Slow::class.java) { rig.run() }
        assertTrue(rig.writes().size < 15)
    }

    // What is asked, and what stops.

    private fun asks(question: Question) {
        rig.asked()
        val head = rig.head
        assertEquals(Halt.Asks(question, head), rig.halted())
        assertEquals(emptyList<String>(), rig.writes())
        rig.over = "0".repeat(40)
        assertEquals("the answer is about another commit", Halt.Asks(question, head), rig.halted())
        rig.over = head
        rig.made()
        assertEquals(rig.rows(), rig.rowsOf(rig.head))
        assertEquals("what was there stays in the history", head, rig.repo.git.history()[1])
    }

    @Test
    fun `another phone's backup is asked about`() {
        some()
        rig.made()
        rig.phone.epoch = "30000000-0000-4000-8000-000000000002"
        asks(Question.ANOTHER_PHONE)
    }

    @Test
    fun `a backup with rows this phone has not is asked about`() {
        some()
        rig.made()
        rig.phone.rows.remove("relation" to "id-1")
        asks(Question.BEHIND)
    }

    @Test
    fun `a backup of later rows is asked about`() {
        some()
        rig.made()
        rig.phone.rows.remove("capture" to "id-2")
        rig.phone.seq = 2
        asks(Question.BEHIND)
    }

    @Test
    fun `a backup that says nothing of itself is asked about`() {
        some()
        rig.made()
        rig.repo.files["campuslife/backup.json"] = "{"
        asks(Question.UNREADABLE_HEAD)
        rig.repo.files.remove("campuslife/backup.json")
        rig.over = null
        asks(Question.UNREADABLE_HEAD)
    }

    @Test
    fun `a backup of a newer app is never written over`() {
        some()
        rig.repo.files["campuslife/backup.json"] = """{"format":2}"""
        rig.asked()
        rig.over = rig.head
        assertEquals(Halt.Stopped.NEWER_FORMAT, rig.halted())
        rig.repo.files["campuslife/backup.json"] = "{\"format\":1,\"x\":\"${"x".repeat(10_000)}\"}"
        rig.over = rig.head
        assertEquals(Halt.Stopped.NEWER_FORMAT, rig.halted())
        assertEquals(emptyList<String>(), rig.writes())
    }

    @Test
    fun `a file called as the app's folder stays`() {
        some()
        rig.repo.files["campuslife"] = "mine"
        assertEquals(Halt.Stopped.IN_THE_WAY, rig.halted())
        assertEquals("mine", rig.repo.files["campuslife"])
    }

    @Test
    fun `rows that are not whole are not sent`() {
        some()
        rig.phone.seq++
        assertEquals(Halt.Stopped.UNSOUND, rig.halted())
        assertEquals(listOf("PUT /repositories/${rig.repo.id}/contents/campuslife/README.md"), rig.writes())
    }

    /** It is asked before every write, so what is made public in the middle gets not one more byte. */
    @Test
    fun `a repository that is made public in the middle is written to no more`() {
        repeat(700) { rig.phone.write("relation", "r-$it") }
        val whole = BackupRig(gitHub, folder.newFolder()).also { other -> repeat(700) { other.phone.write("relation", "r-$it") } }
        whole.made()
        val writes = whole.writes().let { all -> assertEquals("$all", 5, all.size); all.size }
        for (count in 0 until writes) {
            val rig = BackupRig(gitHub, folder.newFolder())
            repeat(700) { rig.phone.write("relation", "r-$it") }
            rig.asked()
            var done = 0
            // The first write of all comes after the branch was looked for.
            gitHub.onTheWayBack = { ask -> if (if (count == 0) "/git/ref" in ask.url.text else ask.method != "GET" && ++done == count) rig.repo.visibility = "public" }

            assertEquals(Halt.Unfit(Unfit.PUBLIC), rig.halted())

            assertEquals(count, rig.writes().size)
            assertTrue(rig.repo.git.history().none { "campuslife/backup.json" in rig.repo.git.filesOf(it) })
            gitHub.onTheWayBack = {}
        }
    }

    @Test
    fun `the branch is the default one, also as it changes in the middle`() {
        some()
        rig.repo.files["README.md"] = "mine"
        rig.repo.branch = "기본/가지 1"
        rig.made()
        rig.phone.write("item", "more")
        rig.repo.git.branchOff("other")
        gitHub.onTheWayBack = { ask -> if (ask.url.text.endsWith("/git/commits") && ask.method == "POST") rig.repo.branch = "other" }

        rig.made()

        assertEquals("other", rig.repo.branch)
        assertEquals(rig.rows(), rig.rowsOf(rig.head))
        rig.repo.branch = "기본/가지 1"
        assertEquals("nothing went to the one before", 2, rig.repo.git.history().size)
    }

    @Test
    fun `the repository the app made is known by its number, also to a phone that goes on`() {
        some()
        rig.made()
        assertNull(manifest()["made_repository_id"])
        rig.repo.files["campuslife/backup.json"] = rig.repo.files.getValue("campuslife/backup.json").replace("\"rows\"", "\"made_repository_id\":${rig.repo.id},\"rows\"")
        rig.phone.write("item", "more")
        rig.made()
        assertEquals(rig.repo.id.toString(), manifest().getValue("made_repository_id").jsonPrimitive.content)
    }

    @Test
    fun `a folder that GitHub does not list whole is not taken for one`() {
        some()
        rig.made()
        rig.repo.git.truncates = { true }
        rig.asked()
        rig.phone.write("item", "more")
        assertThrows(GitHubTrouble.Strange::class.java) { rig.run() }
        assertEquals(emptyList<String>(), rig.writes())
    }

    private fun Ask.text() = body!!.open().use { it.readBytes().decodeToString() }
}
