package campuslife.android.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** An alarm of the plan, or the wake that plans again. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {}
}

/** The clock, the zone, the app or the exact-alarm permission changed, or the device started: plan again. */
class RescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {}
}
