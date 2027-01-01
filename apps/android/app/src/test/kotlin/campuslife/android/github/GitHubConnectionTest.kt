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
        gitHub.instead = { throw GitHubTrouble.Offline().also { assertEquals(Connection.MustRenew(null, loose = true), onDisk) } }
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
            assertEquals("there may be tokens", Connection.MustRenew(null, loose = true), onDisk)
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

        assertEquals(Connection.MustRenew(CHOSEN, loose = true), next.now())
        assertEquals(Connection.MustRenew(CHOSEN, loose = true), onDisk)
        assertEquals("the pair nobody got", 1, gitHub.valid)
        assertEquals(Left.Valid(null, null), next.disconnect())
    }

    @Test
    fun `a refresh whose answer was lost is told of by the end, also by the process that comes after`() {
        rig.approved(connection)
        gitHub.expire()
        gitHub.onTheWayBack = { if (it.url.host == GitHubUrl.WEB) throw GitHubTrouble.Slow() }
        assertThrows(GitHubTrouble.Slow::class.java) { user(connection) }
        gitHub.onTheWayBack = {}

        assertEquals(Left.Valid(null, null), rig.process().disconnect())

        assertEquals(1, gitHub.valid)
    }

    @Test
    fun `a refresh that is under way is on the disk as one that may be lost`() {
        rig.approved(connection)
        gitHub.expire()
        var during: Connection? = null
        gitHub.instead = { null.also { _ -> if (it.url.host == GitHubUrl.WEB) during = onDisk } }

        assertEquals(200, user(connection).status)

        assertTrue(during!!.tokens!!.spent)
        assertFalse(onDisk.tokens!!.spent)
        assertEquals(Left.Nothing, connection.disconnect())
    }

    @Test
    fun `a request for tokens that GitHub turned away is not one whose answer was lost`() {
        val busy = FakeGitHub.answer(429, FakeGitHub.message("limit"))
        val address = gitHub.approve(connection.begin())
        gitHub.instead = { busy }
        assertThrows(GitHubTrouble.Forbidden::class.java) { connection.returned(address) }
        assertEquals(Connection.None, onDisk)

        gitHub.instead = { null }
        rig.approved(connection)
        val held = connection.now()
        gitHub.expire()
        gitHub.instead = { if (it.url.host == GitHubUrl.WEB) busy else null }
        assertThrows(GitHubTrouble.Forbidden::class.java) { user(connection) }
        assertEquals(held, onDisk)
    }

    /** No name was resolved, or no connection made: the code and the refresh token are still on this phone alone. */
    @Test
    fun `a request for tokens that never left the phone leaves nothing behind at GitHub`() {
        val away = { _: Ask -> throw GitHubTrouble.Unreached() }
        val address = gitHub.approve(connection.begin())
        gitHub.instead = away
        assertThrows(GitHubTrouble.Unreached::class.java) { connection.returned(address) }
        assertEquals(Connection.None, onDisk)

        gitHub.instead = { null }
        rig.approved(connection)
        val held = connection.now()
        gitHub.expire()
        gitHub.instead = { if (it.url.host == GitHubUrl.WEB) away(it) else null }
        assertThrows(GitHubTrouble.Unreached::class.java) { user(connection) }
        assertEquals(held, onDisk)

        gitHub.instead = { null }
        assertEquals(Left.Nothing, connection.disconnect())
        assertEquals(0, gitHub.valid)
    }

    /** A wish can be open then, which the next approval takes up. */
    @Test
    fun `an approval whose answer was lost keeps the repository that was asked for`() {
        rig.approved(connection)
        connection.wish(WISH)
        gitHub.revokeAll()
        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }
        val address = gitHub.approve(connection.begin())
        gitHub.onTheWayBack = { throw GitHubTrouble.Offline() }
        assertThrows(GitHubTrouble.Offline::class.java) { connection.returned(address) }
        gitHub.onTheWayBack = {}

        rig.approved(rig.process())

        assertEquals(WISH, onDisk.wish)
    }

    @Test
    fun `nor does one that the phone cannot store forget it`() {
        rig.approved(connection)
        connection.wish(WISH)
        gitHub.revokeAll()
        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }
        val address = gitHub.approve(connection.begin())
        val partial = File(rig.file.parentFile, "${rig.file.name}.partial")
        gitHub.onTheWayBack = { if (it.url.host == GitHubUrl.WEB) partial.mkdirs() }

        assertThrows(GitHubTrouble.NotKept::class.java) { connection.returned(address) }

        assertEquals(WISH, connection.now().wish)
        partial.delete()
        gitHub.onTheWayBack = {}
        rig.approved(connection)
        assertEquals(WISH, onDisk.wish)
    }

    @Test
    fun `settling a wish leaves one that was made since, and ends its own also without an approval`() {
        rig.approved(connection)
        connection.wish(WISH)
        val second = WISH.copy(mark = "second")
        connection.wish(second)

        connection.settled(WISH)
        assertEquals(second, onDisk.wish)

        gitHub.revokeAll()
        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }
        assertEquals(second, onDisk.wish)
        connection.settled(second)
        assertEquals(Connection.MustRenew(null, loose = false), onDisk)
    }

    private fun lostExchange() {
        val address = gitHub.approve(connection.begin())
        gitHub.onTheWayBack = { throw GitHubTrouble.Offline() }
        assertThrows(GitHubTrouble.Offline::class.java) { connection.returned(address) }
        gitHub.onTheWayBack = {}
        rig.approved(connection)
    }

    @Test
    fun `a refresh does not forget an approval whose answer was lost before`() {
        lostExchange()
        gitHub.expire()

        connection.account()

        assertEquals(Left.Valid(null, null), connection.disconnect())
    }

    @Test
    fun `nor does an approval that ended`() {
        lostExchange()
        gitHub.revokeAll()
        assertThrows(GitHubTrouble.Ended::class.java) { connection.account() }

        assertEquals(Connection.MustRenew(null, loose = true), onDisk)
        assertEquals(Left.Valid(null, null), connection.disconnect())
    }

    @Test
    fun `an approval whose answer was lost is told of by the end, before and after another one`() {
        fun lost(connection: GitHubConnection) {
            val address = gitHub.approve(connection.begin())
            gitHub.onTheWayBack = { throw GitHubTrouble.Offline() }
            assertThrows(GitHubTrouble.Offline::class.java) { connection.returned(address) }
            gitHub.onTheWayBack = {}
        }
        lost(connection)
        assertEquals(1, gitHub.valid)
        assertEquals(Left.Valid(null, null), rig.process().disconnect())
        assertEquals(Connection.None, onDisk)

        val next = rig.process()
        lost(next)
        rig.approved(next)
        next.choose(CHOSEN)
        assertEquals("the tokens of now are ended, those nobody got are not", Left.Valid(null, null), rig.process().disconnect())
        assertEquals(2, gitHub.valid)
    }

    @Test
    fun `what the connection of before was still doing neither touches the one made since nor asks for anything`() {
        rig.approved(connection)
        connection.choose(CHOSEN)
        val before = connection.held()
        connection.disconnect()
        rig.approved(connection)
        val since = connection.now()
        gitHub.asked.clear()

        for (step in listOf<(Approval) -> Any?>(
            { it.now() }, { it.account() }, { it.choose(CHOSEN) }, { it.renamed(7, "someone/else") }, { it.wish(Wish.made(8, "a")) }, { it.settled(Wish.made(8, "a")) },
            { it.send { token -> Ask("GET", GitHubUrl.api("/user"), token) } },
        )) assertThrows(GitHubTrouble.Ended::class.java) { step(before) }

        assertEquals(since, connection.now())
        assertEquals(emptyList<String>(), gitHub.asked)
        assertEquals(200, connection.held().send { Ask("GET", GitHubUrl.api("/user"), it) }.status)
    }

    @Test
    fun `a refresh that hangs holds up nothing of the connection made after it`() {
        val hangs = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val slow = rig.process({ ask ->
            gitHub.send(ask).also {
                if ("refresh_token" in ask.body?.open()?.use { body -> body.readBytes() }?.decodeToString().orEmpty() && begun.count == 1L) {
                    begun.countDown()
                    hangs.await()
                }
            }
        })
        rig.approved()
        gitHub.expire()
        val asking = thread { runCatching { user(slow) } }
        begun.await(10, TimeUnit.SECONDS)
        slow.disconnect()
        rig.approved(slow)
        gitHub.expire()
        var status = 0
        val next = thread { status = user(slow).status }
        next.join(10_000)

        assertEquals("a refresh of its own", 200, status)
        val held = slow.now()
        hangs.countDown()
        asking.join(10_000)
        assertEquals(held, slow.now())
        assertEquals("what the one of before got is given up", 1, gitHub.valid)
    }

    @Test
    fun `new tokens that cannot be stored are not used, and the connection has ended`() {
        rig.approved(connection)
        gitHub.expire()
        gitHub.tokensSeen.clear()
        // The partial file cannot be made over a folder of its name.
        File(rig.file.parentFile, "${rig.file.name}.partial").mkdirs()

        val trouble = assertThrows(GitHubTrouble.NotKept::class.java) { user(connection) }

        assertEquals(Left.Nothing, trouble.left)
        assertEquals("the new pair is given up at GitHub too", 0, gitHub.valid)
        assertEquals(Connection.MustRenew(null, loose = false), connection.now())
        assertEquals("only the first, which had ended", 1, gitHub.tokensSeen.size)
    }

    @Test
    fun `no network while renewing leaves the connection as it was`() {
        rig.approved(connection)
        val held = connection.now()
        gitHub.expire()
        gitHub.instead = { if (it.url.host == GitHubUrl.WEB) throw GitHubTrouble.Offline() else null }
        assertThrows(GitHubTrouble.Offline::class.java) { user(connection) }
        assertEquals(Connection.Unchosen(held.tokens!!.spent()), connection.now())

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
        assertEquals(Connection.MustRenew(null, loose = false), onDisk)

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
        assertEquals("the refresh token may still hold", Connection.MustRenew(null, loose = true), connection.now())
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
        assertFalse("GitHub said no: nothing was spent", onDisk.tokens!!.spent)

        assertEquals(200, user(rig.process()).status)
    }

    @Test
    fun `a lost key is a connection to make again, for the same repository`() {
        rig.approved(connection)
        connection.choose(CHOSEN)
        rig.key.lose()

        val next = rig.process()
        assertEquals(Connection.MustRenew(CHOSEN, loose = true), next.now())
        rig.approved(next)

        assertEquals("whose this approval is, is not known yet", CHOSEN.copy(account = null), (next.now() as Connection.Connected).chosen)
    }

    @Test
    fun `giving up a renewal leaves the connection that has to be renewed`() {
        rig.approved(connection)
        connection.choose(CHOSEN)
        gitHub.revokeAll()
        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }

        connection.begin()
        connection.cancel()
        assertEquals(Connection.MustRenew(CHOSEN, loose = false), onDisk)
        assertEquals(Returned.DECLINED, connection.returned(gitHub.decline(connection.begin())))
        assertEquals(Connection.MustRenew(CHOSEN, loose = false), onDisk)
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

    /** GitHub's documentation says of none of the two that it ends the other. */
    @Test
    fun `disconnecting names both tokens to GitHub`() {
        rig.approved(connection)
        val tokens = connection.now().tokens!!
        var sent = ""
        gitHub.instead = { ask -> null.also { sent = ask.body!!.open().use { it.readBytes() }.decodeToString() } }

        connection.disconnect()

        assertEquals("""{"credentials":["${tokens.access}","${tokens.refresh}"]}""", sent)
    }

    @Test
    fun `disconnecting after the key was lost says that GitHub may still take the approval`() {
        rig.approved(connection)
        rig.key.lose()
        val next = rig.process()
        next.begin()
        next.cancel()

        assertEquals(Left.Valid(null, null), next.disconnect())

        assertEquals(1, gitHub.valid)
        assertFalse(rig.file.exists())
    }

    @Test
    fun `an attempt whose key was lost is given up, and lost no approval`() {
        connection.begin()
        rig.key.lose()

        assertEquals(Connection.None, rig.process().now())
    }

    @Test
    fun `tokens that can neither be stored nor given up are said to hold at GitHub`() {
        rig.approved(connection)
        connection.choose(CHOSEN)
        gitHub.expire()
        File(rig.file.parentFile, "${rig.file.name}.partial").mkdirs()
        gitHub.instead = { if (it.url.text.endsWith("/credentials/revoke")) throw GitHubTrouble.Offline() else null }

        val trouble = assertThrows(GitHubTrouble.NotKept::class.java) { user(connection) }

        assertEquals(Left.Valid(time.toEpochMilli() + 28_800_000, time.toEpochMilli() + 15_897_600_000), trouble.left)
        assertEquals(Connection.MustRenew(CHOSEN, loose = true), connection.now())
    }

    /** A worker's request of before the user connected anew. */
    @Test
    fun `GitHub refusing the tokens of before does not end the connection made since`() {
        rig.approved(connection)
        gitHub.instead = { ask ->
            if (ask.url.text.endsWith("/user")) {
                connection.disconnect()
                rig.approved(connection)
                FakeGitHub.answer(401, FakeGitHub.message("Bad credentials"))
            } else {
                null
            }
        }

        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }

        gitHub.instead = { null }
        assertEquals(200, user(connection).status)
    }

    @Test
    fun `GitHub refusing the second tokens does not end the approval that came meanwhile in their place`() {
        rig.approved(connection)
        var refused = 0
        gitHub.instead = { ask ->
            if (!ask.url.text.endsWith("/user")) {
                null
            } else {
                if (++refused == 2) {
                    gitHub.instead = { null }
                    gitHub.revokeAll()
                    assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }
                    rig.approved(connection)
                }
                FakeGitHub.answer(401, FakeGitHub.message("Bad credentials"))
            }
        }

        assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }

        assertEquals(200, user(connection).status)
    }

    @Test
    fun `disconnecting does not wait for a refresh that hangs, and what that gets is given up`() {
        val hangs = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val slow = rig.process({ ask ->
            // GitHub has given the new pair, and the answer is on its way.
            gitHub.send(ask).also {
                if (ask.url.text.endsWith("/access_token") && begun.count == 1L) {
                    begun.countDown()
                    hangs.await()
                }
            }
        })
        rig.approved()
        gitHub.expire()
        val asking = thread { assertThrows(GitHubTrouble.Ended::class.java) { user(slow) } }
        begun.await(10, TimeUnit.SECONDS)
        var left: Left? = null
        val ending = thread { left = slow.disconnect() }
        ending.join(10_000)

        assertFalse("still waiting", ending.isAlive)
        assertEquals(Left.Valid(null, null), left)
        assertEquals(Connection.None, slow.now())

        hangs.countDown()
        asking.join(10_000)
        assertEquals(0, gitHub.valid)
        assertEquals(Connection.None, slow.now())
        assertFalse(rig.file.exists())
    }

    @Test
    fun `a connection the user ended while a refresh could not be stored stays ended`() {
        rig.approved(connection)
        gitHub.expire()
        val partial = File(rig.file.parentFile, "${rig.file.name}.partial")
        partial.mkdirs()
        var ended = false
        gitHub.instead = { ask ->
            if (ask.url.text.endsWith("/credentials/revoke") && !ended) {
                ended = true
                partial.delete()
                connection.disconnect()
            }
            null
        }

        assertThrows(GitHubTrouble.NotKept::class.java) { user(connection) }

        assertEquals(Connection.None, connection.now())
        assertFalse(rig.file.exists())
    }

    @Test
    fun `a process that dies while GitHub is told of the end leaves no tokens, and word that GitHub may not know`() {
        rig.approved(connection)
        var between: Connection? = null
        gitHub.instead = { null.also { between = onDisk } }

        connection.disconnect()

        assertEquals(Connection.MustRenew(null, loose = true), between)
    }

    @Test
    fun `the code of an attempt the user gave up is never exchanged`() {
        val address = gitHub.approve(connection.begin())
        connection.cancel()

        assertEquals(Returned.NOT_OURS, connection.returned(address))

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
    fun `disconnecting deletes the tokens also where the phone has no room for the word that goes before`() {
        rig.approved(connection)
        connection.choose(CHOSEN)
        File(rig.file.parentFile, "${rig.file.name}.partial").mkdirs()

        assertEquals(Left.Nothing, connection.disconnect())

        assertFalse(rig.file.exists())
        assertEquals(Connection.None, connection.now())
        assertEquals(0, gitHub.valid)
    }

    @Test
    fun `an end that GitHub refused is not said to be one`() {
        for (status in listOf(403, 422, 503)) {
            rig.approved(connection)
            gitHub.instead = { if (it.url.text.endsWith("/credentials/revoke")) FakeGitHub.answer(status, FakeGitHub.message("no")) else null }

            assertTrue("$status", connection.disconnect() is Left.Valid)

            gitHub.instead = { null }
            assertEquals(Connection.None, onDisk)
        }
    }

    @Test
    fun `under a connection that was ended no approval is begun`() {
        rig.approved(connection)
        val before = connection.held()
        connection.disconnect()

        assertThrows(GitHubTrouble.Ended::class.java) { before.begin() }

        assertEquals(Connection.None, onDisk)
        assertTrue(connection.held().begin().text.contains("/login/oauth/authorize?"))
    }

    @Test
    fun `a refresh that GitHub turns away after the end brings no connection back`() {
        rig.approved(connection)
        gitHub.expire()
        gitHub.instead = { ask ->
            if (ask.url.host == GitHubUrl.WEB) {
                connection.disconnect()
                throw GitHubTrouble.Limited(60)
            }
            null
        }

        assertThrows(GitHubTrouble.Ended::class.java) { connection.account() }

        assertEquals(Connection.None to Connection.None, connection.now() to onDisk)
    }

    @Test
    fun `an approval begun while GitHub is told of the end is not taken back with it`() {
        rig.approved(connection)
        var page: GitHubUrl? = null
        gitHub.instead = { null.also { _ -> if (it.url.text.endsWith("/credentials/revoke")) page = connection.begin() } }

        connection.disconnect()

        gitHub.instead = { null }
        assertEquals(Returned.APPROVED, connection.returned(gitHub.approve(page!!)))
        assertEquals(200, user(connection).status)
    }

    /** A worker asked for it, and another account approved before the answer was there. */
    @Test
    fun `the name of an account is not put on the approval that came after its tokens`() {
        rig.approved(connection)
        connection.choose(CHOSEN.copy(account = null))
        val first = gitHub.user.login
        gitHub.onTheWayBack = {
            if (it.url.text.endsWith("/user")) {
                gitHub.onTheWayBack = {}
                gitHub.revokeAll()
                assertThrows(GitHubTrouble.Ended::class.java) { user(connection) }
                gitHub.user = gitHub.account()
                rig.approved(connection)
            }
        }

        assertEquals(first, connection.account())

        assertEquals(CHOSEN.copy(account = null), connection.now().chosen)
        assertEquals(gitHub.user.login, connection.account())
        assertEquals(gitHub.user.login, connection.now().chosen?.account)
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
        val WISH = Wish("first", 8, "campuslife-backup")
    }
}
