package campuslife.android.play

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** An audio file ready to sound (#179 decision 3). Not safe for two threads at once; silent until [play]. */
interface Sound : Closeable {
    /** How long it is; null when the file does not say. */
    val lengthMs: Long?

    /** Where it is. */
    val atMs: Long

    fun play()

    fun pause()

    fun seek(ms: Long)
}

/** What a [Sound] tells of itself, on any thread. */
interface SoundEvents {
    /** It played to its end. */
    fun onEnd()

    /** The phone cannot play the file. The [Sound] is good for nothing more. */
    fun onFailed()

    /** The system's player died under it, and not for the file: opened again it plays. The [Sound] is good for nothing more. */
    fun onDied()
}

/**
 * Opens a file as a [Sound], off the main thread. Throws FileNotFoundException when the file is not there, and another
 * IOException when it is nothing the phone plays.
 */
typealias OpenSound = (File, SoundEvents) -> Sound

/** How the app's playing is announced to the system: speech, the user asked for. */
internal val SPEECH: AudioAttributes =
    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

/**
 * Where a sound is, by what the platform's player answers. One whose server died answers 0 and throws nothing, so a 0 is
 * no place it is at, but where it was put ([put]) or where it began.
 */
internal class Position {
    @Volatile
    private var ms = 0L

    fun put(at: Long) {
        ms = at
    }

    /** The place, as the player [answered]. */
    fun read(answered: Long): Long {
        if (answered > 0) ms = answered
        return ms
    }
}

/**
 * The platform's MediaPlayer over a file opened read-only. The player keeps a descriptor of its own, so a copy deleted
 * meanwhile still plays to its end, as [PlatformPdf][campuslife.android.ui.PlatformPdf] still draws.
 */
class PlatformSound private constructor(private val player: MediaPlayer) : Sound {
    private val position = Position()

    override val lengthMs: Long? = player.duration.toLong().takeIf { it > 0 }

    override val atMs: Long
        get() {
            var answered = 0L
            unlessReleased { answered = player.currentPosition.toLong() }
            return position.read(answered)
        }

    override fun play() = unlessReleased { player.start() }

    override fun pause() = unlessReleased { player.pause() }

    /** To the time itself and not the key frame before it, as a transcript's line begins between two. */
    override fun seek(ms: Long) = unlessReleased {
        player.seekTo(ms, MediaPlayer.SEEK_CLOSEST)
        position.put(ms)
    }

    override fun close() = player.release()

    /**
     * Only a call after the release throws. A player that failed does not: its listener is told, later and on another
     * thread, and once more for each call meanwhile that plays, stops or moves it. Asked where it is, it may answer all the
     * same ([Position]).
     */
    private fun unlessReleased(call: () -> Unit) = try {
        call()
    } catch (released: IllegalStateException) {
        Log.w(TAG, "a player that was released was asked", released)
        Unit
    }

    companion object {
        private const val TAG = "PlatformSound"

        fun open(file: File, events: SoundEvents): Sound {
            val player = MediaPlayer()
            try {
                player.setAudioAttributes(SPEECH)
                FileInputStream(file).use { player.setDataSource(it.fd) }
                player.setOnCompletionListener { events.onEnd() }
                player.setOnErrorListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) events.onDied() else events.onFailed()
                    true
                }
                player.prepare()
                return PlatformSound(player)
            } catch (unopened: Exception) {
                player.release()
                throw if (unopened is IOException) unopened else IOException("not a sound the platform opens", unopened)
            }
        }
    }
}
