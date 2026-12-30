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
 * The app's one player (#236 decision 10): it plays with [speaker] for whichever destination asked last. Each destination
 * has a [Seat], where its recording is and how that stands; one at a time holds the player, and only that one sounds or is
 * to sound. So what stops the sound, headphones, a call, a recording that starts, the app left ([hush]), stops the one there
 * is, whose ever it is; and a seat that asks takes the player from the one before, which stops where it was and
 * plays on from there when it asks again.
 */
class Player(private val speaker: Speaker, private val scope: CoroutineScope) {
    /** Told holding [lock]. */
    interface Owner {
        /** It rests at [ms] of its file, or was put there: told before [Seat.heard] says so, so who hears that finds the place kept. */
        fun rests(ms: Long)

        /** Its file played to its end: [Seat.ended] is to be called with what follows. */
        fun ended()

        /** The file it was given is gone. */
        fun lost()
    }

    /**
     * How it plays, where in its file, and how long that is, once known. [placed] counts the places it was put at, so the
     * screen goes to a place asked for and not after each one that sounds.
     */
    data class Heard(val playing: Playing, val ms: Long, val lengthMs: Long? = null, val placed: Int = 0)

    /** Guards every seat, and what its destination keeps with it: one for all, so no two wait for each other. */
    val lock = Any()

    /** The seat that has the player, silent or not; null when none took it, or the one that did has no recording open. */
    private var holder: Seat? = null

    init {
        scope.launch { speaker.recording.collect { if (it) stop(Stop.RECORDING) } }
    }

    /** Whether this phone records now: nothing plays meanwhile. */
    val recording: StateFlow<Boolean> get() = speaker.recording

    /** A place at the player for a destination, which [owner] is of. */
    fun seat(owner: Owner): Seat = Seat(owner)

    /** The app is not on the screen: whatever sounds, or is to, stops (#179 decision 4). */
    fun hush() = stop(Stop.AWAY)

    private fun stop(why: Stop) {
        synchronized(lock) { holder?.stop(why) }
    }

    /**
     * The recording a destination has open: what [Playing] says it does, and where it is while it sounds. It tells [owner]
     * where it rests, for that is the place kept.
     */
    inner class Seat internal constructor(private val owner: Owner) {
        private val now = MutableStateFlow<Heard?>(null)

        /** Null while no recording is open. */
        val heard: StateFlow<Heard?> = now.asStateFlow()

        /** Null until the file comes. */
        private var source: Source? = null
        private val sound: Sound? get() = (source as? Source.Opened)?.sound
        private var ticking: Job? = null

        /** A recording was opened at [ms] of a file that is to come ([load]), in place of the one before. */
        fun begin(ms: Long, playing: Playing) {
            synchronized(lock) {
                silence()
                turn(Heard(Playing.Paused(), ms), playing)
            }
        }

        /** The part after one that played did not come and is fetched again: it is to sound when it is here. */
        fun goOn() {
            synchronized(lock) { now.value?.let { turn(it, Playing.Waiting(goingOn = true)) } }
        }

        /** The file came, as the open [attempt]; the same one again changes nothing. */
        fun load(file: File, attempt: Int) {
            synchronized(lock) {
                if (now.value == null || source?.attempt == attempt) return
                silence()
                if (free()) open(file, attempt) else measure(Source.Closed(file, attempt))
            }
        }

        /** Holding [lock]: another has the player, so the file is opened for its length alone and closed again. */
        private fun measure(closed: Source.Closed) {
            source = closed
            scope.launch {
                val length = try {
                    speaker.open(closed.file, Unheard).use { it.lengthMs }
                } catch (gone: FileNotFoundException) {
                    // It is fetched again once it is asked for.
                    return@launch
                } catch (unreadable: IOException) {
                    Log.w(TAG, "a recording does not play", unreadable)
                    return@launch synchronized(lock) { if (source === closed) happened(PlayEvent.Failed) }
                }
                synchronized(lock) { if (source === closed) measured(length) }
            }
        }

        /** Holding [lock]: its file is [lengthMs] long, told together with the place. False when the place it is at is past that. */
        private fun measured(lengthMs: Long?): Boolean {
            val was = now.value ?: return false
            return put(was.copy(lengthMs = lengthMs), was.ms)
        }

        /** Holding [lock]: whether the player is this one's, or would be without another's sound, had or awaited, ending. */
        private fun free(): Boolean = when (holder?.takeIf { it !== this }?.now?.value?.playing) {
            null, is Playing.Paused, is Playing.Unplayable -> true
            is Playing.Undecided, is Playing.Waiting, Playing.Sounding -> false
        }

        /** Holding [lock]: the player is this one's from now on. The one that had it stops where it is, and opens its file anew to go on. */
        private fun take() {
            val before = holder?.takeIf { it !== this }
            holder = this
            before?.leave()
        }

        /** Holding [lock]: another has the player. */
        private fun leave() {
            stop(Stop.AWAY)
            val was = source
            silence()
            source = was?.let { Source.Closed(it.file, it.attempt) }
        }

        /** Holding [lock]. */
        private fun open(file: File, attempt: Int) {
            take()
            val opening = Source.Opening(file, attempt)
            source = opening
            scope.launch {
                val opened = try {
                    speaker.open(file, Events(opening))
                } catch (gone: FileNotFoundException) {
                    return@launch synchronized(lock) { if (source === opening) owner.lost() }
                } catch (unreadable: IOException) {
                    Log.w(TAG, "a recording does not play", unreadable)
                    return@launch spent(opening, PlayEvent.Failed)
                }
                synchronized(lock) { if (source === opening) ready(opening, opened) else opened.close() }
            }
        }

        /** The file is large, and the user is asked whether to fetch it. */
        fun questioned() = happened(PlayEvent.Questioned)

        /** The user said yes to that. */
        fun agreed() = happened(PlayEvent.Agreed)

        /** The file did not come. */
        fun notHere() = happened(PlayEvent.NotHere)

        fun play() {
            synchronized(lock) {
                happened(PlayEvent.Asked(ready = sound != null))
                // Not before it is asked for: a file that kills the player each time would do so without end.
                val was = source
                if (was is Source.Closed && now.value?.playing is Playing.Waiting) open(was.file, was.attempt)
            }
        }

        fun pause() = happened(PlayEvent.Held)

        fun stop(why: Stop) = happened(PlayEvent.Stopped(why))

        /** The user went to a place of the recording that no part here has. */
        fun nowhere() = happened(PlayEvent.Nowhere)

        /** Its file played to its end, and [next] follows. */
        fun ended(next: Next) = happened(PlayEvent.Ended(next))

        /** To [ms] of the file, sounding on from there or silent as it was; false when that is past its end. */
        fun seek(ms: Long): Boolean = synchronized(lock) {
            val was = now.value ?: return@synchronized false
            put(was, ms, asked = true).also { there -> if (there) happened(PlayEvent.Moved) }
        }

        /** Sounds from [ms] of the file, silent as it was or not. */
        fun playFrom(ms: Long) {
            // The place first: it would sound from where it was till then, and from its start when there is no such place.
            synchronized(lock) { if (seek(ms)) play() }
        }

        /** No recording is open any more. */
        fun drop() {
            synchronized(lock) {
                if (now.value == null) return
                silence()
                now.value = null
                if (holder === this) {
                    holder = null
                    speaker.focus.give()
                }
            }
        }

        private inner class Events(private val of: Source.Opening) : SoundEvents {
            override fun onEnd() = synchronized(lock) { if (isOpen(of) && now.value?.playing == Playing.Sounding) owner.ended() }

            override fun onFailed() = spent(of, PlayEvent.Failed)

            override fun onDied() = spent(of, PlayEvent.Died)
        }

        /** Whether [opening], or what it opened, is still what plays. */
        private fun isOpen(opening: Source.Opening): Boolean = source.let { it === opening || (it as? Source.Opened)?.from === opening }

        /** Holding [lock]: [opened] is what sounds from now on. */
        private fun ready(opening: Source.Opening, opened: Sound) {
            if (now.value == null) return opened.close()
            source = Source.Opened(opening, opened)
            if (measured(opened.lengthMs)) happened(PlayEvent.Ready)
        }

        /**
         * Holding [lock]: at [ms] of the file, which the user [asked] for or it was at, or, when that is past its end, silent
         * at its start; false then. [was] is told with that place, in one.
         */
        private fun put(was: Heard, ms: Long, asked: Boolean = false): Boolean {
            val length = was.lengthMs
            val past = length != null && ms > length + SLACK_MS
            val at = if (past) 0 else ms.coerceIn(0, length ?: Long.MAX_VALUE)
            sound?.seek(at)
            owner.rests(at)
            now.value = was.copy(ms = at, placed = if (asked) was.placed + 1 else was.placed)
            if (past) happened(PlayEvent.PastEnd)
            return !past
        }

        /** The player of what [opening] opened is good for nothing more, for [why]. */
        private fun spent(opening: Source.Opening, why: PlayEvent) {
            synchronized(lock) {
                if (!isOpen(opening)) return
                happened(why)
                silence()
                source = Source.Closed(opening.file, opening.attempt)
            }
        }

        private fun happened(event: PlayEvent) {
            synchronized(lock) {
                val was = now.value ?: return
                val playing = was.playing.after(event)
                if (playing != was.playing) turn(was, playing)
            }
        }

        /**
         * Holding [lock]: from [was] to [wanted], or to silence and why when the phone does not let it. All that sounds or is
         * to sound comes through here, so none does while the phone records or another sounds, and the phone's sound is held
         * from the asking on, but while the user is asked in turn: headphones pulled out while the file is awaited are told of
         * too (#179 decision 4).
         */
        private fun turn(was: Heard, wanted: Playing) {
            if (wanted !is Playing.Silent) take()
            val why = when {
                wanted is Playing.Silent -> null
                speaker.recording.value -> Stop.RECORDING
                !speaker.focus.take(this@Player::stop) -> Stop.OTHER_SOUND
                else -> null
            }
            val playing = if (why == null) wanted else wanted.after(PlayEvent.Stopped(why))
            when {
                playing == Playing.Sounding -> aloud(was)
                was.playing == Playing.Sounding -> hush(was, playing)
                else -> now.value = was.copy(playing = playing)
            }
            if (playing is Playing.Silent && holder === this) speaker.focus.give()
        }

        /** Holding [lock]. */
        private fun aloud(was: Heard) {
            sound?.play()
            now.value = was.copy(playing = Playing.Sounding)
            ticking = scope.launch {
                while (true) {
                    delay(TICK_MS)
                    synchronized(lock) { if (now.value?.playing == Playing.Sounding) sound?.let { at -> now.update { it.copy(ms = at.atMs) } } }
                }
            }
        }

        /** Holding [lock]: silent, and resting where it was heard. */
        private fun hush(was: Heard, playing: Playing) {
            ticking?.cancel()
            val at = sound?.let {
                it.pause()
                it.atMs
            } ?: was.ms
            owner.rests(at)
            now.value = was.copy(playing = playing, ms = at)
        }

        /** Holding [lock]: nothing sounds, and what still opens will not. */
        private fun silence() {
            ticking?.cancel()
            sound?.close()
            source = null
        }

        private fun MutableStateFlow<Heard?>.update(change: (Heard) -> Heard) {
            value = value?.let(change)
        }
    }

    /** What a file opened for its length alone tells. */
    private object Unheard : SoundEvents {
        override fun onEnd() = Unit

        override fun onFailed() = Unit

        override fun onDied() = Unit
    }

    /** The file a seat was given, from its coming on. */
    private sealed class Source(val file: File, val attempt: Int) {
        class Opening(file: File, attempt: Int) : Source(file, attempt)

        class Opened(val from: Opening, val sound: Sound) : Source(from.file, from.attempt)

        /** Nothing plays it now: what did is good for nothing more, or another seat has the player. */
        class Closed(file: File, attempt: Int) : Source(file, attempt)
    }

    private companion object {
        const val TAG = "Player"

        /** How often the place is told while it sounds. */
        const val TICK_MS = 250L

        /** How far past the end of its file a time may be and still be its end: the timeline and the file are cut by two clocks. */
        const val SLACK_MS = 1_000L
    }
}
