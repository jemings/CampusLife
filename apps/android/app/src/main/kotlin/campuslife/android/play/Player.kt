package campuslife.android.play

import android.util.Log
import campuslife.android.lectures.Next
import campuslife.android.lectures.PlayEvent
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.lectures.after
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the app plays with: the player of a file, the phone's sound, and whether this phone records now. */
class Speaker(val open: OpenSound, val focus: SoundFocus, val recording: StateFlow<Boolean>)

/**
 * Plays the one recording open: what [Playing] says it does, done with [speaker], and where it is while it sounds. It
 * tells [owner] where it rests, for that is the place kept. [lock] is the owner's, so neither waits for the other.
 */
class Player(private val speaker: Speaker, private val scope: CoroutineScope, private val lock: Any, private val owner: Owner) {
    /** Told holding [lock]. */
    interface Owner {
        /** It rests at [ms] of its file. */
        fun rests(ms: Long)

        /** Its file played to its end: [ended] is to be called with what follows. */
        fun ended()

        /** The file it was given is gone. */
        fun lost()
    }

    /**
     * How it plays, where in its file, and how long that is, once known. [placed] counts the places it was put at, so the
     * screen goes to a place asked for and not after each one that sounds.
     */
    data class Heard(val playing: Playing, val ms: Long, val lengthMs: Long? = null, val placed: Int = 0)

    private val now = MutableStateFlow<Heard?>(null)

    /** Null while no recording is open. */
    val heard: StateFlow<Heard?> = now.asStateFlow()

    private var sound: Sound? = null

    /** The open whose file [sound] is, or is being opened. */
    private var loaded: Int? = null
    private var ticking: Job? = null

    init {
        scope.launch { speaker.recording.collect { if (it) stop(Stop.RECORDING) } }
    }

    /** How one the user asks for begins: waiting for its file, or silent while the phone records. */
    fun asked(): Playing = Playing.Paused().after(PlayEvent.Asked(ready = false, recording = speaker.recording.value))

    /** A recording was opened at [ms] of a file that is to come ([load]), in place of the one before. */
    fun begin(ms: Long, playing: Playing) {
        synchronized(lock) {
            silence()
            now.value = Heard(playing, ms)
            if (playing is Playing.Paused) speaker.focus.give()
        }
    }

    /** The part after one that played did not come and is fetched again: it is to sound when it is here. */
    fun goOn() {
        val asked = asked()
        synchronized(lock) { now.update { it.copy(playing = if (asked is Playing.Waiting) Playing.Waiting(goingOn = true) else asked) } }
    }

    /** The file came, as the open [attempt]; the same one again changes nothing. */
    fun load(file: File, attempt: Int) {
        synchronized(lock) {
            if (now.value == null || loaded == attempt) return
            silence()
            loaded = attempt
        }
        scope.launch {
            val opened = try {
                speaker.open(file, Events(attempt))
            } catch (gone: FileNotFoundException) {
                return@launch synchronized(lock) { if (loaded == attempt) owner.lost() }
            } catch (unreadable: IOException) {
                Log.w(TAG, "a recording does not play", unreadable)
                return@launch failed(attempt)
            }
            synchronized(lock) { if (loaded == attempt) ready(opened) else opened.close() }
        }
    }

    /** The file did not come. */
    fun notHere() = happened(PlayEvent.NotHere)

    fun play() = synchronized(lock) { happened(PlayEvent.Asked(ready = sound != null, recording = speaker.recording.value)) }

    fun pause() = happened(PlayEvent.Held)

    fun stop(why: Stop) = happened(PlayEvent.Stopped(why))

    /** The user went to a place of the recording that no part here has. */
    fun nowhere() = happened(PlayEvent.Nowhere)

    /** Its file played to its end, and [next] follows. */
    fun ended(next: Next) = happened(PlayEvent.Ended(next))

    /** To [ms] of the file, sounding on from there or silent as it was. */
    fun seek(ms: Long) {
        synchronized(lock) {
            val was = now.value ?: return
            val at = ms.coerceIn(0, was.lengthMs ?: Long.MAX_VALUE)
            sound?.seek(at)
            now.value = was.copy(ms = at, placed = was.placed + 1)
            happened(PlayEvent.Moved)
            owner.rests(at)
        }
    }

    /** No recording is open any more. */
    fun drop() {
        synchronized(lock) {
            if (now.value == null) return
            silence()
            now.value = null
            speaker.focus.give()
        }
    }

    private inner class Events(private val attempt: Int) : SoundEvents {
        override fun onEnd() = synchronized(lock) { if (loaded == attempt && now.value?.playing == Playing.Sounding) owner.ended() }

        override fun onFailed() = failed(attempt)
    }

    /** Holding [lock]: [opened] is what sounds from now on. */
    private fun ready(opened: Sound) {
        val was = now.value ?: return opened.close()
        sound = opened
        val length = opened.lengthMs
        if (length != null && was.ms > length + SLACK_MS) {
            now.value = was.copy(ms = 0, lengthMs = length)
            owner.rests(0)
            return happened(PlayEvent.Stopped(Stop.PAST_END))
        }
        val at = minOf(was.ms, length ?: was.ms)
        if (at > 0) opened.seek(at)
        now.value = was.copy(ms = at, lengthMs = length)
        happened(PlayEvent.Ready)
    }

    private fun failed(attempt: Int) {
        synchronized(lock) {
            if (loaded != attempt) return
            closeSound()
            val was = now.value ?: return
            // Said even of one that rests: it will not play when asked.
            now.value = was.copy(playing = Playing.Paused(Stop.UNPLAYABLE))
            speaker.focus.give()
            owner.rests(was.ms)
        }
    }

    private fun happened(event: PlayEvent) {
        synchronized(lock) {
            val was = now.value ?: return
            val playing = was.playing.after(event)
            if (playing == was.playing) return
            when {
                playing == Playing.Sounding -> aloud()
                was.playing == Playing.Sounding -> hush(playing)
                else -> now.value = was.copy(playing = playing)
            }
            if (now.value?.playing is Playing.Paused) speaker.focus.give()
        }
    }

    /** Holding [lock]. */
    private fun aloud() {
        val given = speaker.focus.take(::stop)
        if (given) sound?.play()
        now.update { it.copy(playing = if (given) Playing.Sounding else Playing.Paused(Stop.OTHER_SOUND)) }
        if (!given) return
        ticking = scope.launch {
            while (true) {
                delay(TICK_MS)
                synchronized(lock) { if (now.value?.playing == Playing.Sounding) sound?.let { at -> now.update { it.copy(ms = at.atMs) } } }
            }
        }
    }

    /** Holding [lock]: silent, and resting where it was heard. */
    private fun hush(playing: Playing) {
        ticking?.cancel()
        val at = sound?.let {
            it.pause()
            it.atMs
        }
        now.update { it.copy(playing = playing, ms = at ?: it.ms) }
        now.value?.let { owner.rests(it.ms) }
    }

    /** Holding [lock]: nothing sounds, and what still opens will not. */
    private fun silence() {
        loaded = null
        closeSound()
    }

    private fun closeSound() {
        ticking?.cancel()
        sound?.close()
        sound = null
    }

    private fun MutableStateFlow<Heard?>.update(change: (Heard) -> Heard) {
        value = value?.let(change)
    }

    private companion object {
        const val TAG = "Player"

        /** How often the place is told while it sounds. */
        const val TICK_MS = 250L

        /** How far past the end of its file a time may be and still be its end: the timeline and the file are cut by two clocks. */
        const val SLACK_MS = 1_000L
    }
}
