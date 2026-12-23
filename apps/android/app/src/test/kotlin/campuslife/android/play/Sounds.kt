package campuslife.android.play

import campuslife.android.lectures.Stop
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

/** The seat of [owner], the one destination there is, at a player of its own; [lock] is the player's. */
@Suppress("TestFunctionName", "UNUSED_PARAMETER")
internal fun Player(speaker: Speaker, scope: CoroutineScope, lock: Any, owner: Player.Owner): Player.Seat = Player(speaker, scope).seat(owner)

/** What a recording plays with in a test: files that make no sound and move only when told to, and the phone's sound. */
internal class Sounds : SoundFocus {
    class Made(val file: File, private val events: SoundEvents, override val lengthMs: Long) : Sound {
        /** What the platform's player answers when asked where it is, which its last breath makes 0. */
        @Volatile
        private var answers = 0L
        private val position = Position()

        override var atMs: Long
            get() = position.read(answers)
            set(ms) {
                answers = ms
            }

        @Volatile
        var sounds = false

        @Volatile
        var closed = false

        override fun play() {
            check(!closed)
            sounds = true
        }

        override fun pause() {
            sounds = false
        }

        override fun seek(ms: Long) {
            check(!closed)
            answers = ms
            position.put(ms)
        }

        override fun close() {
            sounds = false
            closed = true
        }

        /** It plays to its end. */
        fun end() {
            sounds = false
            atMs = lengthMs
            events.onEnd()
        }

        fun fail() = events.onFailed()

        /** What the phone plays with died under it; the news of that comes later ([die]). */
        fun loseServer() {
            answers = 0
        }

        fun die() {
            loseServer()
            events.onDied()
        }
    }

    val made = CopyOnWriteArrayList<Made>()

    /** How long the file of each Blob is; a minute when it is not among them. */
    val lengths = ConcurrentHashMap<String, Long>()

    /** The Blobs the phone does not play. */
    val unplayable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Whether the system gives the sound when asked. */
    @Volatile
    var free = true

    /** Whom to tell that the sound is lost; null while it is not held. */
    val taken = MutableStateFlow<((Stop) -> Unit)?>(null)

    val lost: ((Stop) -> Unit)? get() = taken.value

    fun open(file: File, events: SoundEvents): Sound {
        if (!file.exists()) throw FileNotFoundException(file.path)
        if (file.name in unplayable) throw IOException("no sound")
        return Made(file, events, lengths[file.name] ?: 60_000).also { made += it }
    }

    /** The one that sounds; two at once is a failure of the test. */
    fun sounding(): Made? = made.filter { it.sounds }.also { check(it.size < 2) { "two sound at once" } }.singleOrNull()

    override fun take(lost: (Stop) -> Unit): Boolean {
        if (free) taken.value = lost
        return free
    }

    override fun give() {
        taken.value = null
    }
}
