package campuslife.android.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.record.Recordings

/**
 * What goes on whichever destination shows (#15 decision 11): the recording going on, first so that the lowest window has
 * it in sight, that no screen lock protects the data (#3 decision 12), and how many Captures are on their way to the Hub.
 * Nothing going on takes no room.
 */
fun statusLines(deviceSecure: Boolean, recording: Recordings.State, timetable: Campus.Timetable, toSend: Int): List<StatusLine> {
    val line = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    return buildList {
        if (recording is Recordings.State.Recording) {
            add(StatusLine("recording") { Text(recordingLine(recording, timetable), line, style = MaterialTheme.typography.bodyMedium) })
        }
        if (!deviceSecure) add(StatusLine("device-not-secure") { DeviceNotSecure(line) })
        if (toSend > 0) {
            add(StatusLine("to-send") { Text(stringResource(R.string.status_to_send, toSend), line, style = MaterialTheme.typography.bodyMedium) })
        }
    }
}

/** A line of a [StatusArea]; [key] tells one that begins from one that only says something else. */
class StatusLine(val key: String, val content: @Composable () -> Unit)

/** "자료구조 녹음 중": the recording's course, and whether it is paused. */
@Composable
fun recordingLine(recording: Recordings.State.Recording, timetable: Campus.Timetable): String {
    val title = timetable.courses.firstOrNull { it.id == recording.courseId }?.title.orEmpty()
    return stringResource(if (recording.paused) R.string.record_paused else R.string.record_recording, title)
}
