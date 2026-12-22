package campuslife.android.ui

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock that says what [now] says, so a test turns the time. */
class TestClock(private val zone: ZoneId = ZoneOffset.UTC, private val now: () -> Instant) : Clock() {
    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): Clock = TestClock(zone, now)

    override fun instant(): Instant = now()
}
