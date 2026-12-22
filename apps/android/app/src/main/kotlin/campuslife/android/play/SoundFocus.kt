package campuslife.android.play

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import campuslife.android.lectures.Stop

/** The phone's sound, which one app has at a time (#179 decision 4). */
interface SoundFocus {
    /**
     * Takes it, or keeps it; false when the system does not give it, as in a call. Until [give], [lost] is told why it is
     * to be silent: it does not sound again of itself.
     */
    fun take(lost: (Stop) -> Unit): Boolean

    fun give()
}

/**
 * The system's audio focus, and its word that the headphones came out. A sound that only asks others to be quieter for a
 * moment, as a notification's, stops nothing. Calls come one at a time.
 */
class AndroidSoundFocus(private val context: Context) : SoundFocus {
    private class Held(val request: AudioFocusRequest, val headphones: BroadcastReceiver)

    private val audio = context.getSystemService(AudioManager::class.java)
    private var held: Held? = null

    override fun take(lost: (Stop) -> Unit): Boolean {
        if (held != null) return true
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(SPEECH)
            .setOnAudioFocusChangeListener(
                { change -> if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) lost(Stop.OTHER_SOUND) },
                Handler(Looper.getMainLooper()),
            )
            .build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        val headphones = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = lost(Stop.HEADPHONES)
        }
        ContextCompat.registerReceiver(context, headphones, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        held = Held(request, headphones)
        return true
    }

    override fun give() {
        val was = held ?: return
        held = null
        context.unregisterReceiver(was.headphones)
        audio.abandonAudioFocusRequest(was.request)
    }
}
