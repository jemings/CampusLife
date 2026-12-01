package campuslife.android.record

import java.io.File

/**
 * The seam over the platform recorder (decision 13, D15): it writes one recording as files of at most five minutes,
 * each of which plays alone once closed. The timeline and the Capture are not its concern.
 */
interface SegmentRecorder {
    /** What the recorder reports; called on whatever thread the platform reports on. */
    interface Listener {
        /** [file] is being written now. */
        fun onSegmentOpened(file: File)

        /** [file] is complete. */
        fun onSegmentClosed(file: File)

        /** The recorder stopped on its own; what it wrote so far stays. */
        fun onError(cause: Throwable)
    }

    /** Starts writing into [first], reports it opened, and asks [next] for each file after it. */
    fun start(first: File, next: () -> File, listener: Listener)

    fun pause()

    fun resume()

    /** Stops and reports the file being written closed. */
    fun stop()
}

/** The clocks of a recording's timeline (E15): the monotonic clock of this boot, the wall clock, and the boot. */
interface RecordingClock {
    /** Monotonic nanoseconds since boot (elapsedRealtimeNanos). */
    fun monoNs(): Long

    /** Unix milliseconds. */
    fun wallMs(): Long

    /** The boot the monotonic clock belongs to. */
    fun bootId(): String
}
