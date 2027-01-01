package campuslife.android.github

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubConnection.Returned
import campuslife.android.ui.TestClock
import java.io.File
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

/** The approval from the press to its end, each step of it as a process that dies there leaves it. */
@RunWith(AndroidJUnit4::class)
class GitHubConnectionTest {
    private var time = Instant.parse("2027-01-02T03:00:00Z")
    private val clock = TestClock { time }

    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val gitHub = FakeGitHub(clock)

    private val rig by lazy { GitHubRig(gitHub, File(folder.root, "connection"), clock) }
    private val connection by lazy { rig.process() }
    private val onDisk: Connection get() = ConnectionFile(rig.file, rig.key.sealer).read()

    @Test
    fun `one press and one approval connect, without a request before it`() {
        val page = connection.begin()
        assertEquals(emptyList<String>(), gitHub.asked)

        assertEquals(Returned.APPROVED, connection.returned(gitHub.approve(page)))

        val held = connection.now() as Connection.Unchosen
        assertTrue(gitHub.works(held.tokens.access))
        assertEquals(held, onDisk)
        assertEquals(listOf("POST /login/oauth/access_token"), gitHub.asked)
    }

    @Test
    fun `an approval that comes back to another process is taken`() {
        val page = connection.begin()

        val next = rig.process()
        assertEquals(Returned.APPROVED, next.returned(gitHub.approve(page)))

        assertTrue(next.now() is Connection.Unchosen)
    }

    @Test
    fun `every attempt has a state and a challenge of its own`() {
        val pages = List(5) { connection.begin().text }

        assertEquals(5, pages.map { it.substringAfter("&state=").substringBefore("&") }.toSet().size)
        assertEquals(5, pages.map { it.substringAfter("&code_challenge=").substringBefore("&") }.toSet().size)
        val verifier = (connection.now() as Connection.UnderWay).attempt.verifier
        assertFalse("the verifier is for GitHub's answer alone", pages.any { verifier in it })
    }

    @Test
    fun `a code with another state, or none, is never exchanged, and the attempt goes on`() {
        val page = connection.begin()
        val good = gitHub.approve(page)
        val code = good.substringAfter("code=").substringBefore("&")

        for (bad in listOf("campuslife://github?code=$code&state=other", "campuslife://github?code=$code", "campuslife://github?error=access_denied&state=other")) {
            assertEquals(bad, Returned.NOT_OURS, connection.returned(bad))
        }

        assertEquals(emptyList<String>(), gitHub.asked)
        assertEquals(Returned.APPROVED, connection.returned(good))
    }

    @Test
    fun `a code nobody asked for is never exchanged`() {
        assertEquals(Returned.NOT_OURS, connection.returned("campuslife://github?code=abc&state=def"))

        assertEquals(emptyList<String>(), gitHub.asked)
        assertEquals(Connection.None, connection.now())
    }

    @Test
    fun `a code that comes again is not exchanged again`() {
        val address = gitHub.approve(connection.begin())
        connection.returned(address)
        val held = connection.now()
        gitHub.asked.clear()

        assertEquals(Returned.NOT_OURS, connection.returned(address))
        assertEquals(Returned.NOT_OURS, rig.process().returned(address))

        assertEquals(emptyList<String>(), gitHub.asked)
        assertEquals(held, onDisk)
    }

    /** The attempt is spent on the disk before the code is sent: what a process that dies in between leaves cannot be sent again. */
    @Test
    fun `an attempt is used once, whatever becomes of its exchange`() {
        val address = gitHub.approve(connection.begin())
        gitHub.instead = { throw GitHubTrouble.Offline().also { assertEquals(Connection.None, onDisk) } }
        assertThrows(GitHubTrouble.Offline::class.java) { connection.returned(address) }
        gitHub.instead = { null }
        gitHub.asked.clear()

        assertEquals(Returned.NOT_OURS, connection.returned(address))

        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `the code of an installation is never exchanged`() {
        connection.begin()
        assertEquals(Returned.NOT_OURS, connection.returned(gitHub.install(gitHub.repo())))
        rig.approved(connection)
        gitHub.asked.clear()

        assertEquals(Returned.NOT_OURS, connection.returned(gitHub.install(gitHub.repo())))

        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `the attempt before no longer counts once another is begun`() {
        val before = gitHub.approve(connection.begin())
        val page = connection.begin()

        assertEquals(Returned.NOT_OURS, connection.returned(before))
        assertEquals(Returned.APPROVED, connection.returned(gitHub.approve(page)))
    }

    @Test
    fun `an approval that comes hours later, or under another clock, is asked for again`() {
        for (later in listOf(3601L, -3601L)) {
            val address = gitHub.approve(connection.begin())
            time = time.plusSeconds(later)
            assertEquals(Returned.LATE, connection.returned(address))
            assertEquals(Connection.None, connection.now())
        }
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `a user who declines is not connected`() {
        assertEquals(Returned.DECLINED, connection.returned(gitHub.decline(connection.begin())))

        assertEquals(Connection.None, onDisk)
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `what GitHub's sign-in refuses is told apart`() {
        fun saying(error: String) = gitHub.approve(connection.begin()).let { address ->
            gitHub.instead = { FakeGitHub.answer(200, buildJsonObject { put("error", error) }) }
            try {
                connection.returned(address)
                null
            } catch (trouble: GitHubTrouble) {
                trouble::class.java
            }
        }
        assertEquals(GitHubTrouble.Ended::class.java, saying("bad_verification_code"))
        assertEquals(GitHubTrouble.AppRefused::class.java, saying("incorrect_client_credentials"))
        assertEquals(GitHubTrouble.EmailUnconfirmed::class.java, saying("unverified_user_email"))
        assertEquals(GitHubTrouble.Strange::class.java, saying("something_new"))
        assertEquals(Connection.None, connection.now())
    }

    @Test
    fun `an answer that is no token pair is not stored`() {
        for (said in listOf("{}", "{\"access_token\":\"a b\"}", "{\"access_token\":\"a\\nb\"}", "{\"access_token\":5}", "{\"access_token\":\"a\",\"expires_in\":0}", "[]", "<html>")) {
            val address = gitHub.approve(connection.begin())
            gitHub.instead = { Answer(200, emptyMap(), said.encodeToByteArray()) }
            assertThrows(said, GitHubTrouble.Strange::class.java) { connection.returned(address) }
            assertEquals(Connection.None, onDisk)
        }
    }

    @Test
    fun `a token near its end is renewed before it is used`() {
        rig.approved(connection)
        val before = connection.now().tokens!!
        time = time.plusSeconds(28_800 - 60)
        gitHub.tokensSeen.clear()

        assertEquals(200, user(connection).status)

        val after = connection.now().tokens!!
        assertNotEquals(before.access, after.access)
        assertEquals(listOf(after.access), gitHub.tokensSeen)
    }

    /** GitHub ends the old pair as it answers, so a pair used before it is on the disk is a connection that one crash ends. */
    @Test
    fun `new tokens are on the disk before the first request that carries them`() {
        rig.approved(connection)
        gitHub.expire()
        val carried = mutableListOf<String>()
        gitHub.instead = { ask -> null.also { ask.token?.let { if (gitHub.works(it) && it != onDisk.tokens?.access) carried += it } } }

        assertEquals(200, user(connection).status)

        assertEquals("used and not on the disk", emptyList<String>(), carried)
        assertEquals(200, user(rig.process()).status)
    }

    @Test
    fun `a process that dies between GitHub's answer and the disk has to connect again, and is told so`() {
        rig.approved(connection)
        connection.choose(CHOSEN)
        gitHub.expire()
        gitHub.onTheWayBack = { if (it.url.host == GitHubUrl.WEB) throw GitHubTrouble.Offline() }
        assertThrows(GitHubTrouble.Offline::class.java) { user(connection) }
        gitHub.onTheWayBack = {}

        val next = rig.process()
        assertThrows(GitHubTrouble.Ended::class.java) { user(next) }

        assertEquals(Connection.MustRenew(CHOSEN), next.now())
        assertEquals(Connection.MustRenew(CHOSEN), onDisk)
    }

    @Test
    fun `new tokens that cannot be stored are not used, and the connection has ended`() {
        rig.approved(connection)
        gitHub.expire()
        gitHub.tokensSeen.clear()
        // The partial file cannot be made over a folder of its name.
        File(rig.file.parentFile, "${rig.file.name}.partial").mkdirs()

        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }

        assertEquals(Connection.MustRenew(null), connection.now())
        assertEquals("only the first, which had ended", 1, gitHub.tokensSeen.size)
    }

    @Test
    fun `no network while renewing leaves the connection as it was`() {
        rig.approved(connection)
        val held = connection.now()
        gitHub.expire()
        gitHub.instead = { if (it.url.host == GitHubUrl.WEB) throw GitHubTrouble.Offline() else null }
        assertThrows(GitHubTrouble.Offline::class.java) { user(connection) }
        assertEquals(held, connection.now())

        gitHub.instead = { null }
        assertEquals(200, user(connection).status)
    }

    @Test
    fun `requests side by side renew once`() {
        rig.approved(connection)
        gitHub.expire()
        gitHub.asked.clear()
        val all = CountDownLatch(8)
        val statuses = Collections.synchronizedList(mutableListOf<Int>())
        val threads = List(8) {
            thread {
                all.countDown()
                all.await(10, TimeUnit.SECONDS)
                statuses += user(connection).status
            }
        }
        threads.forEach { it.join(20_000) }

        assertEquals(List(8) { 200 }, statuses)
        assertEquals(1, gitHub.asked.count { it == "POST /login/oauth/access_token" })
    }

    @Test
    fun `an approval the user ended at GitHub ends here with one try to renew it`() {
        rig.approved(connection)
        gitHub.revokeAll()
        gitHub.asked.clear()

        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }
        assertEquals(listOf("GET /user", "POST /login/oauth/access_token"), gitHub.asked)
        assertEquals(Connection.MustRenew(null), onDisk)

        gitHub.asked.clear()
        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }
        assertEquals("nothing more is asked", emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `a token GitHub refuses right after it gave it ends the connection, and no third is asked for`() {
        rig.approved(connection)
        gitHub.instead = { if (it.token != null) FakeGitHub.answer(401, FakeGitHub.message("Bad credentials")) else null }
        gitHub.asked.clear()

        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }

        assertEquals(listOf("GET /user", "POST /login/oauth/access_token", "GET /user"), gitHub.asked)
        assertEquals(Connection.MustRenew(null), connection.now())
    }

    @Test
    fun `a clock that is set far on renews once and goes on`() {
        rig.approved(connection)
        gitHub.instead = { null }
        time = time.plusSeconds(400L * 24 * 60 * 60)
        gitHub.asked.clear()

        repeat(3) { assertEquals(200, user(connection).status) }

        assertEquals(1, gitHub.asked.count { it == "POST /login/oauth/access_token" })
    }

    @Test
    fun `an app GitHub no longer takes keeps the connection for the version that it does`() {
        rig.approved(connection)
        gitHub.expire()

        val old = rig.process(secret = "old")
        assertThrows(GitHubTrouble.AppRefused::class.java) { user(old) }

        assertEquals(200, user(rig.process()).status)
    }

    @Test
    fun `a lost key is a connection to make again, for the same repository`() {
        rig.approved(connection)
        connection.choose(CHOSEN)
        rig.key.lose()

        val next = rig.process()
        assertEquals(Connection.MustRenew(CHOSEN), next.now())
        rig.approved(next)

        assertEquals(CHOSEN, (next.now() as Connection.Connected).chosen)
    }

    @Test
    fun `giving up a renewal leaves the connection that has to be renewed`() {
        rig.approved(connection)
        connection.choose(CHOSEN)
        gitHub.revokeAll()
        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }

        connection.begin()
        connection.cancel()
        assertEquals(Connection.MustRenew(CHOSEN), onDisk)
        assertEquals(Returned.DECLINED, connection.returned(gitHub.decline(connection.begin())))
        assertEquals(Connection.MustRenew(CHOSEN), onDisk)
    }

    @Test
    fun `disconnecting ends the tokens at GitHub and here`() {
        rig.approved(connection)
        connection.choose(CHOSEN)

        assertEquals(Left.Nothing, connection.disconnect())

        assertEquals(0, gitHub.valid)
        assertEquals(Connection.None, connection.now())
        assertFalse(rig.file.exists())
        gitHub.asked.clear()
        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `disconnecting without a network deletes here, and says until when GitHub still takes the tokens`() {
        rig.approved(connection)
        gitHub.instead = { throw GitHubTrouble.Offline() }

        val left = connection.disconnect()

        assertEquals(Left.Valid(time.toEpochMilli() + 28_800_000, time.toEpochMilli() + 15_897_600_000), left)
        assertFalse(rig.file.exists())
    }

    @Test
    fun `no token, code or secret is logged, whatever goes wrong`() {
        val address = gitHub.approve(connection.begin())
        connection.returned(address)
        val tokens = connection.now().tokens!!
        gitHub.instead = { throw GitHubTrouble.Offline() }
        connection.disconnect()
        gitHub.instead = { null }
        rig.approved(connection)
        gitHub.revokeAll()
        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }

        val logged = ShadowLog.getLogs().joinToString("\n") { "${it.msg} ${it.throwable?.stackTraceToString()}" }
        for (secret in listOf(tokens.access, tokens.refresh!!, gitHub.secret, address, "ghu_", "ghr_")) assertFalse(secret in logged)
    }

    private fun user(connection: GitHubConnection): Answer = connection.send { Ask("GET", GitHubUrl.api("/user"), it) }

    private companion object {
        val CHOSEN = Chosen("someone", Repository(7, 8, "someone/notes", made = true))
    }
}
