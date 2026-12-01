package campuslife.android.ui

import campuslife.android.campus.Campus
import campuslife.android.record.Recordings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn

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
    private val chosen = MutableStateFlow<String?>(null)

    val timetable: StateFlow<Campus.Timetable> =
        campus.observe().stateIn(scope, SharingStarted.Eagerly, Campus.Timetable(emptyList(), emptyList()))

    val state: StateFlow<Recordings.State> = recordings.state

    val recovered: StateFlow<List<Recordings.Recovered>> = recordings.recovered

    /** The course the next recording is of: the one a pre-class notification named, or the one the user picked. */
    val course: StateFlow<String?> = chosen.asStateFlow()

    fun choose(courseId: String?) {
        chosen.value = courseId
    }

    /** Starts recording the course chosen; the user taps for it, with the app in the foreground (D19). */
    fun start() {
        chosen.value?.let(commands::start)
    }

    fun pause() = commands.pause()

    fun resume() = commands.resume()

    fun stop() = commands.stop()

    fun dismissRecovered() = recordings.dismissRecovered()
}
