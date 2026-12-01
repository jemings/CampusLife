package campuslife.android.alarm

import android.content.Context
import android.content.Intent
import campuslife.android.data.UserData
import java.time.Clock
import java.time.Duration

/**
 * Sets the plan's alarms with AlarmManager (decision 9): exact ones when SCHEDULE_EXACT_ALARM is granted, otherwise
 * approximate ones, and a wake [REPLAN_EVERY] to plan again while nothing else does.
 */
class AlarmScheduler(
    private val context: Context,
    private val items: () -> List<UserData.ItemView>,
    private val settings: AlarmSettings,
    private val clock: Clock,
) {
    /** Replaces the alarms set by the last plan with those the Items shown ask for now. */
    fun replan() {}

    /** An alarm of the plan went off: its notification, then the next plan. */
    fun fired(intent: Intent) {}

    companion object {
        const val ACTION_FIRE = "campuslife.android.alarm.FIRE"
        const val ACTION_REPLAN = "campuslife.android.alarm.REPLAN"

        /** What a pre-class notification opens: recording for the course in [EXTRA_COURSE_ID] (D19; PR7 records). */
        const val ACTION_RECORD = "campuslife.android.action.RECORD"
        const val EXTRA_COURSE_ID = "course_id"
        const val CHANNEL_CLASS = "class"
        const val CHANNEL_REMINDER = "reminder"
        val REPLAN_EVERY: Duration = Duration.ofDays(1)
    }
}
