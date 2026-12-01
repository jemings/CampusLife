package campuslife.android.alarm

import campuslife.android.data.UserData
import java.time.Duration
import java.time.Instant

/** The pre-class alarm, a device-local setting and no contract field, so an iPad does not ring as well (decision 9). */
data class ClassAlarms(val enabled: Boolean = true, val leadMinutes: Int = DEFAULT_LEAD_MINUTES) {
    init {
        require(leadMinutes in 0..MAX_LEAD_MINUTES) { "a lead of $leadMinutes minutes" }
    }

    companion object {
        const val DEFAULT_LEAD_MINUTES = 10
        const val MAX_LEAD_MINUTES = 120
    }
}

enum class AlarmKind { CLASS, REMINDER }

/** One local notification at [at]; [key] names it across plans, so a plan replaces the one before it. */
data class Alarm(
    val key: String,
    val at: Instant,
    val kind: AlarmKind,
    val itemId: String,
    val title: String,
    /** A class's start; null for a reminder. */
    val startsAt: Instant? = null,
    /** A class's room. */
    val detail: String? = null,
)

/** Which alarms the Items shown ask for (decision 9, D19): the soonest [MAX_ALARMS] within [HORIZON] after now. */
object AlarmPlanner {
    val HORIZON: Duration = Duration.ofDays(8)
    const val MAX_ALARMS = 100

    fun plan(items: List<UserData.ItemView>, classAlarms: ClassAlarms, now: Instant): List<Alarm> = emptyList()
}
