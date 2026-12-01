package campuslife.android.record

import campuslife.android.campus.Campus
import campuslife.android.data.CaptureOutbox
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.StateFlow

/**
 * The recordings of this device (decision 13): it owns each recording's timeline and Capture, and keeps both in
 * [root] as it goes, so a recording whose process died is sealed from what it left (D7).
 */
class Recordings(
    private val root: File,
    private val campus: Campus,
    private val captures: CaptureOutbox,
    private val recorder: () -> SegmentRecorder,
    private val clock: RecordingClock,
) {
    sealed interface State {
        data object Idle : State

        data class Recording(val captureId: String, val courseId: String, val paused: Boolean) : State
    }

    /** A recording whose process died, sealed from what it left; shown as recovered on this device only. */
    data class Recovered(val captureId: String, val courseId: String, val startedAt: Instant)

    val state: StateFlow<State> get() = TODO()

    val recovered: StateFlow<List<Recovered>> get() = TODO()

    fun start(courseId: String): String = TODO()

    fun pause(): Unit = TODO()

    fun resume(): Unit = TODO()

    fun interrupted(on: Boolean): Unit = TODO()

    fun silenced(on: Boolean): Unit = TODO()

    fun stop(): Unit = TODO()

    fun recover(): Unit = TODO()

    fun dismissRecovered(): Unit = TODO()
}
