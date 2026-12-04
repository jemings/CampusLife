package campuslife.android.record

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import campuslife.android.ui.RecordCommands

/** The device's clocks: elapsedRealtimeNanos, the wall clock, and Settings.Global.BOOT_COUNT as the boot (decision 13). */
class AndroidRecordingClock(private val context: Context) : RecordingClock {
    override fun monoNs(): Long = SystemClock.elapsedRealtimeNanos()

    override fun wallMs(): Long = System.currentTimeMillis()

    override fun bootId(): String = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        .takeIf { it >= 0 }?.toString() ?: UNKNOWN_BOOT

    private companion object {
        /** A device that does not count its boots: its mono_ns are then comparable within one recording only. */
        const val UNKNOWN_BOOT = "unknown"
    }
}

/** Sends the screen's commands to [RecordingService]; a start comes from the screen the user tapped, in the foreground. */
class ServiceRecordCommands(private val context: Context) : RecordCommands {
    override fun start(courseId: String) {
        context.startForegroundService(intent(RecordingService.ACTION_START).putExtra(RecordingService.EXTRA_COURSE_ID, courseId))
    }

    override fun pause() {
        context.startService(intent(RecordingService.ACTION_PAUSE))
    }

    override fun resume() {
        context.startService(intent(RecordingService.ACTION_RESUME))
    }

    override fun stop() {
        context.startService(intent(RecordingService.ACTION_STOP))
    }

    private fun intent(action: String) = Intent(context, RecordingService::class.java).setAction(action)
}
