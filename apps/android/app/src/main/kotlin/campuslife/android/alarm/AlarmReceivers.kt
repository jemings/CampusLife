package campuslife.android.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import campuslife.android.CampusLifeApplication
import kotlin.concurrent.thread

/** An alarm of the plan, or the wake that plans again. The plan reads the store, so it runs off the main thread. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = offMain(context) { it.fired(intent) }
}

/** The clock, the zone, the app or the exact-alarm permission changed, or the device started: plan again. */
class RescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = offMain(context) { it.replan() }
}

/** [work] on a thread of its own; Android keeps the process for it until it finishes the broadcast it came with. */
private fun BroadcastReceiver.offMain(context: Context, work: (AlarmScheduler) -> Unit) {
    val pending: BroadcastReceiver.PendingResult? = goAsync()
    val alarms = (context.applicationContext as CampusLifeApplication).graph.alarms
    thread(name = "alarm-plan") {
        try {
            work(alarms)
        } finally {
            pending?.finish()
        }
    }
}
