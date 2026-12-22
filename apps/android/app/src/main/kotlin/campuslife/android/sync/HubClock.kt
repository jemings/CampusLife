package campuslife.android.sync

import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The Hub's clock beside this phone's [clock], from the Date its answers carry. The Hub refuses a recall made more than
 * [FARTHEST_AHEAD] past its own clock (D41), and a refused one is lost, so the user is told before it is made. What was
 * heard goes on by [elapsedMs], which no setting of the clock moves, and is kept only while the process lives: until an
 * answer comes nothing is known.
 */
class HubClock(private val clock: Clock, private val elapsedMs: () -> Long) {
    data class Heard(val at: Instant, val elapsedMs: Long)

    private val last = MutableStateFlow<Heard?>(null)

    val heard: StateFlow<Heard?> = last.asStateFlow()

    /** An answer of the paired Hub came just now, sent at [at] by its clock. */
    fun hear(at: Instant) {
        last.value = Heard(at, elapsedMs())
    }

    /** Whether the Hub would refuse a recall made now, had it come by now. */
    fun phoneAhead(): Boolean {
        val heard = last.value ?: return false
        return clock.instant() > heard.at.plusMillis(elapsedMs() - heard.elapsedMs) + FARTHEST_AHEAD
    }

    companion object {
        /** HARNESS, "Hub가 recall을 받는 규칙": exactly this far is taken. */
        val FARTHEST_AHEAD: Duration = Duration.ofHours(24)
    }
}
