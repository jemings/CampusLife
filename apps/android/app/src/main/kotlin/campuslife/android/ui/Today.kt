package campuslife.android.ui

import campuslife.wire.DISPLAY_ZONE
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * Today in Seoul on [clock]: again at each Seoul midnight while the process lives, and each time a screen is looked at
 * again ([lookAgain]), as a sleeping phone's timer runs late.
 */
class Today(private val clock: Clock) {
    private val looked = MutableStateFlow(0)

    /** Counts the [lookAgain]s, for what else is read from the clock then. */
    val looks: StateFlow<Int> = looked.asStateFlow()

    val days: Flow<LocalDate> = merge(midnights(), looked.map { today() }).distinctUntilChanged()

    /** A screen shows again, or the device's clock was set: the day is read again from the clock. */
    fun lookAgain() {
        looked.value += 1
    }

    private fun today(): LocalDate = LocalDate.now(clock.withZone(SEOUL))

    private fun midnights(): Flow<LocalDate> = flow {
        while (true) {
            val today = today()
            emit(today)
            val next = today.plusDays(1).atStartOfDay(SEOUL).toInstant()
            delay(Duration.between(clock.instant(), next).toMillis().coerceAtLeast(1))
        }
    }

    private companion object {
        val SEOUL: ZoneId = ZoneId.of(DISPLAY_ZONE)
    }
}
