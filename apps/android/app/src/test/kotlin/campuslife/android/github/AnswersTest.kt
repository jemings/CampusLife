package campuslife.android.github

import campuslife.android.github.FakeGitHub.Companion.answer
import campuslife.android.github.FakeGitHub.Companion.message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** When GitHub wants fewer requests, and what its refusals are. */
class AnswersTest {
    private var now = 1_000_000L
    private val sent = mutableListOf<Ask>()
    private var next = answer(200, message("ok"))
    private val http = Unhurried({ ask -> next.also { sent += ask } }, { now })
    private val user = Ask("GET", GitHubUrl.api("/user"), "ghu_synthetic")

    @Test
    fun `no request goes until the time GitHub named has passed`() {
        next = answer(429, message("slow down"), "retry-after" to "90")
        assertEquals(90L, limited().seconds)
        next = answer(200, message("ok"))

        now += 89_000
        repeat(5) { assertEquals(1L, limited().seconds) }
        assertEquals(1, sent.size)

        now += 1_000
        assertEquals(200, http.send(user).status)
    }

    @Test
    fun `a used up hour is waited out by GitHub's clock and not the phone's`() {
        // Sat, 02 Jan 2027 00:00:00 GMT
        next = answer(
            403, message("API rate limit exceeded"),
            "x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "1798849200", "date" to "Sat, 02 Jan 2027 00:00:00 GMT",
        )

        assertEquals(1_798_849_200L - 1_798_848_000L, limited().seconds)
    }

    @Test
    fun `a limit that names no time is waited out for the minute the documentation asks`() {
        for (told in listOf(
            answer(429, message("")),
            answer(403, message("You have exceeded a secondary rate limit.")),
            answer(403, message(""), "x-ratelimit-remaining" to "0"),
            answer(429, message(""), "retry-after" to "soon"),
        )) {
            next = told
            assertEquals(60L, limited().seconds)
            now += 60_000
        }
    }

    @Test
    fun `no time GitHub names stops the app for ever, or not at all`() {
        next = answer(429, message(""), "retry-after" to "99999999999")
        assertEquals(86_400L, limited().seconds)
        now += 86_400_000
        next = answer(429, message(""), "retry-after" to "-5")
        assertEquals(1L, limited().seconds)
    }

    @Test
    fun `a limit of the API leaves ending the approval, which is counted apart`() {
        next = answer(403, message(""), "retry-after" to "90")
        limited()
        next = answer(202, message(""))

        assertEquals(202, http.send(Ask("POST", GitHubUrl.api("/credentials/revoke"))).status)
    }

    @Test
    fun `a refusal that is no limit is an answer`() {
        next = answer(403, message("Resource not accessible by integration"), "x-ratelimit-remaining" to "4999")

        assertEquals(403, http.send(user).status)
        assertThrows(GitHubTrouble.Forbidden::class.java) { http.send(user).done() }
    }

    @Test
    fun `what GitHub refuses is told apart`() {
        assertThrows(GitHubTrouble.Ended::class.java) { answer(401, message("")).done() }
        assertThrows(GitHubTrouble.Missing::class.java) { answer(404, message("")).done() }
        assertThrows(GitHubTrouble.Forbidden::class.java) { answer(451, message("")).done() }
        assertThrows(GitHubTrouble.Down::class.java) { answer(502, message("")).done() }
        assertThrows(GitHubTrouble.Strange::class.java) { answer(304, message("")).done() }
        assertFalse(assertThrows(GitHubTrouble.Invalid::class.java) { answer(422, message("")).done() }.exists)
    }

    /** kotlinx.serialization puts the text it could not read into what it throws. */
    @Test
    fun `an answer that cannot be read is not told of by its text`() {
        for (text in listOf("ghu_secret", "{\"access_token\":\"ghu_secret\"", "")) {
            val thrown = assertThrows(GitHubTrouble.Strange::class.java) { Answer(200, emptyMap(), text.encodeToByteArray()).json().members() }
            assertFalse(thrown.stackTraceToString().contains("ghu_secret"))
        }
        val members = answer(200, message("ghu_secret")).json().members()
        for (read in listOf({ members.number("message") }, { members.text("other") }, { members.flag("message") }, { members.list("message") })) {
            assertFalse(assertThrows(GitHubTrouble.Strange::class.java) { read() }.stackTraceToString().contains("ghu_secret"))
        }
        assertTrue(members.text("message") == "ghu_secret")
    }

    private fun limited(): GitHubTrouble.Limited = assertThrows(GitHubTrouble.Limited::class.java) { http.send(user) }
}
