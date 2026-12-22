package campuslife.android.sync

import campuslife.android.ui.TestClock
import java.time.Duration
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whether this phone's clock is so far past the Hub's that a recall made now would be refused (#66 decision 6, D41). */
class HubClockTest {
    private var phone = NOW
    private var elapsed = 5_000L
    private val hubClock = HubClock(TestClock { phone }) { elapsed }
    private val hub = FakeHub()
    private val client = HubClient("http://hub.test/".toHttpUrl(), FakeHub.HUB_ID, FakeHub.TOKEN, OkHttpClient.Builder().addInterceptor(hub).build(), hubClock::hear)

    @Test
    fun `a day ahead is taken, as the Hub takes it, and any more is not`() {
        hubClock.hear(NOW)
        phone = NOW + Duration.ofHours(24)
        assertFalse(hubClock.phoneAhead())

        phone += Duration.ofMillis(1)
        assertTrue(hubClock.phoneAhead())

        phone = NOW - Duration.ofDays(400)
        assertFalse("a clock behind is refused by no rule", hubClock.phoneAhead())
    }

    @Test
    fun `the Hub's clock goes on as time does, whatever this phone's is set to`() {
        hubClock.hear(NOW)
        elapsed += Duration.ofDays(3).toMillis()
        phone = NOW + Duration.ofDays(3)
        assertFalse(hubClock.phoneAhead())

        phone += Duration.ofDays(2)
        assertTrue(hubClock.phoneAhead())
    }

    @Test
    fun `any answer of the Hub tells its clock, a refusal too, and one without a Date tells nothing`() {
        phone = NOW + Duration.ofDays(2)
        client.hub()
        assertEquals(null, hubClock.heard.value)
        assertFalse(hubClock.phoneAhead())

        hub.date = "Wed, 04 Mar 2026 01:00:00 GMT"
        hub.refuseToken = "unauthorized"
        client.hub()

        assertEquals(HubClock.Heard(NOW, elapsed), hubClock.heard.value)
        assertTrue(hubClock.phoneAhead())
    }

    @Test
    fun `an answer that is not of the paired Hub tells nothing`() {
        hub.date = "Wed, 04 Mar 2026 01:00:00 GMT"
        for (from in listOf(null, "9f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a")) {
            hub.once({ true }) { hub.response(it, 200, "{}", hub = from) }
            assertThrows(HubTrouble::class.java) { client.hub() }
        }

        assertEquals(null, hubClock.heard.value)
    }

    private companion object {
        val NOW: Instant = Instant.parse("2026-03-04T01:00:00Z")
    }
}
