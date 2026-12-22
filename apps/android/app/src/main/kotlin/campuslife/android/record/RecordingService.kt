package campuslife.android.record

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The microphone foreground service a recording runs in (decision 13). START_NOT_STICKY: the system does not start
 * it again after it killed the process, and the next time the app opens it seals what the recording left.
 *
 * The recording runs on a thread of its own with a Looper: MediaRecorder reports there, and the store it seals into
 * refuses the main thread.
 */
class RecordingService : Service() {
    private val recordings by lazy { (application as CampusLifeApplication).graph.recordings }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val thread = HandlerThread("recording").apply { start() }
    private val handler = Handler(thread.looper)
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private var listening = false

    /** A call: the audio mode goes to IN_CALL or IN_COMMUNICATION and back. */
    private val modes = AudioManager.OnModeChangedListener { mode -> recordings.interrupted(inCall(mode)) }

    /** The system silencing this app's microphone; an app sees only its own recordings' configurations. */
    private val silencing = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            recordings.silenced(silenced(configs))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        // A service started in the foreground says so at once, before the recording starts on its thread.
        if (action == ACTION_START) startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        handler.post {
            try {
                when (action) {
                    ACTION_START -> start(intent.getStringExtra(EXTRA_COURSE_ID))
                    ACTION_PAUSE -> recordings.pause()
                    ACTION_RESUME -> recordings.resume()
                    ACTION_STOP -> {
                        recordings.stop()
                        finish()
                    }
                    else -> finishIfIdle()
                }
            } catch (failure: Exception) {
                // Recordings ends a recording whose journal or seal fails, so what lands here was not foreseen: it is
                // logged and the app stays up; a recording it ended takes the service down with it.
                Log.w(TAG, "recording command $action failed", failure)
                finishIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.post(::stopListening)
        thread.quitSafely()
        scope.cancel()
        super.onDestroy()
    }

    private fun start(courseId: String?) {
        if (courseId == null || recordings.state.value != Recordings.State.Idle) return finishIfIdle()
        // A call under way as the recording starts is part of it from its start.
        recordings.interrupted(inCall(audio.mode))
        try {
            recordings.start(courseId)
        } catch (_: Exception) {
            // The course is gone, or the microphone could not start: there is nothing to record into.
            return finish()
        }
        startListening()
        // What changed before the listeners came, and whether the system silences this recording, now it runs.
        recordings.interrupted(inCall(audio.mode))
        recordings.silenced(silenced(audio.activeRecordingConfigurations))
        // A recorder that stops on its own ends the recording: the service ends with it.
        scope.launch {
            recordings.state.first { it == Recordings.State.Idle }
            handler.post(::finish)
        }
    }

    private fun startListening() {
        if (listening) return
        listening = true
        audio.addOnModeChangedListener({ handler.post(it) }, modes)
        audio.registerAudioRecordingCallback(silencing, handler)
    }

    private fun stopListening() {
        if (!listening) return
        listening = false
        audio.removeOnModeChangedListener(modes)
        audio.unregisterAudioRecordingCallback(silencing)
    }

    private fun finishIfIdle() {
        if (recordings.state.value == Recordings.State.Idle) finish()
    }

    private fun finish() {
        stopListening()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.record_channel), NotificationManager.IMPORTANCE_LOW))
        val opens = PendingIntent.getActivity(
            this,
            0,
            // To the activity there is, whatever the app opened over it, as the system's file picker.
            Intent(this, MainActivity::class.java)
                .setAction(MainActivity.ACTION_SHOW_RECORDING)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.record_notification))
            .setContentIntent(opens)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun inCall(mode: Int) = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION

    private fun silenced(configs: List<AudioRecordingConfiguration>) = configs.any { it.isClientSilenced }

    companion object {
        const val ACTION_START = "campuslife.android.record.START"
        const val ACTION_PAUSE = "campuslife.android.record.PAUSE"
        const val ACTION_RESUME = "campuslife.android.record.RESUME"
        const val ACTION_STOP = "campuslife.android.record.STOP"
        const val EXTRA_COURSE_ID = "course_id"
        private const val TAG = "RecordingService"
        private const val CHANNEL = "recording"
        private const val NOTIFICATION_ID = 1
    }
}
