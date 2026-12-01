package campuslife.android.ui

import campuslife.android.campus.Campus
import campuslife.android.record.Recordings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** What the recording screen asks of the recording service; it records in the foreground, as the user asked. */
interface RecordCommands {
    fun start(courseId: String)

    fun pause()

    fun resume()

    fun stop()
}

/** What the recording screen shows: the course to record, the recording going on, and recordings recovered. */
class RecordModel(
    private val recordings: Recordings,
    private val commands: RecordCommands,
    campus: Campus,
    scope: CoroutineScope,
) {
    val timetable: StateFlow<Campus.Timetable> get() = TODO()

    val state: StateFlow<Recordings.State> get() = TODO()

    val recovered: StateFlow<List<Recordings.Recovered>> get() = TODO()

    /** The course the next recording is of. */
    val course: StateFlow<String?> get() = TODO()

    fun choose(courseId: String?): Unit = TODO()

    fun start(): Unit = TODO()

    fun pause(): Unit = TODO()

    fun resume(): Unit = TODO()

    fun stop(): Unit = TODO()

    fun dismissRecovered(): Unit = TODO()
}
