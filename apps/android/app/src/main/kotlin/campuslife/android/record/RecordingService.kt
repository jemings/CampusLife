package campuslife.android.record

import android.app.Service
import android.content.Intent
import android.os.IBinder

/** The microphone foreground service a recording runs in (decision 13). */
class RecordingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = TODO()

    companion object {
        const val ACTION_START = "campuslife.android.record.START"
        const val ACTION_PAUSE = "campuslife.android.record.PAUSE"
        const val ACTION_RESUME = "campuslife.android.record.RESUME"
        const val ACTION_STOP = "campuslife.android.record.STOP"
        const val EXTRA_COURSE_ID = "course_id"
    }
}
