package campuslife.android.github

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What counts as GitHub's answer to an approval, of everything another app or page can open the app with. */
class ComingBackTest {
    @Test
    fun `an approval and a refusal are read`() {
        val approved = ComingBack.of("campuslife://github?code=abc123&state=st-A_te") as ComingBack.Approved
        assertEquals("abc123" to "st-A_te", approved.code to approved.state)
        assertTrue(ComingBack.of("campuslife://github/?state=s&code=c&iss=https%3A%2F%2Fgithub.com%2Flogin%2Foauth") is ComingBack.Approved)

        val refused = ComingBack.of("campuslife://github?error=access_denied&error_description=The+user+has+denied&state=s") as ComingBack.Refused
        assertEquals("access_denied" to "s", refused.error to refused.state)
    }

    @Test
    fun `what comes after an installation is no answer to us, whatever it carries`() {
        assertNull(ComingBack.of("campuslife://github?code=c&installation_id=1&setup_action=install"))
        assertNull(ComingBack.of("campuslife://github?code=c&state=s&installation_id=1"))
        assertNull(ComingBack.of("campuslife://github?code=c&state=s&setup_action=install"))
    }

    @Test
    fun `anything else is nothing`() {
        for (bad in listOf(
            "", "campuslife:", "campuslife://github", "campuslife://github?", "campuslife://github?code=c", "campuslife://github?state=s",
            "campuslife://other?code=c&state=s", "campuslife://github:1?code=c&state=s", "campuslife://a@github?code=c&state=s",
            "campuslife://github/else?code=c&state=s", "campuslife://github?code=c&state=s#x", "https://github.com?code=c&state=s",
            "campuslife://github?code=c&state=s&state=t", "campuslife://github?code=c&code=d&state=s", "campuslife://github?code=c&error=e&state=s",
            "campuslife://github?code=&state=s", "campuslife://github?code=c&state=", "campuslife://github?code=a%0Ab&state=s",
            "campuslife://github?code=a b&state=s", "campuslife://github?error=%zz&state=s", "campuslife://github?code=${"c".repeat(5000)}&state=s",
        )) assertNull(bad, ComingBack.of(bad))
    }
}
