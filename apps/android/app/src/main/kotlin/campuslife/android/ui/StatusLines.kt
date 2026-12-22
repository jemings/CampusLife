package campuslife.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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

/**
 * What the user began that was not stored, or can no longer be, until [onDismiss]; [onOpen] shows it again. Its buttons are
 * told apart by [named], what it is of, as one such line may stand below another.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ToldLine(text: String, named: String, onDismiss: () -> Unit, modifier: Modifier = Modifier, onOpen: (() -> Unit)? = null) {
    Column(modifier.fillMaxWidth()) {
        Text(text, color = MaterialTheme.colorScheme.error)
        FlowRow(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onOpen != null) ToldButton(R.string.told_open, R.string.told_open_named, named, onOpen)
            ToldButton(R.string.create_lost_dismiss, R.string.told_dismiss_named, named, onDismiss)
        }
    }
}

@Composable
private fun ToldButton(@StringRes label: Int, @StringRes description: Int, named: String, onClick: () -> Unit) {
    val told = stringResource(description, named)
    TextButton(onClick, Modifier.semantics { contentDescription = told }) { Text(stringResource(label)) }
}

/** What a press at the foot of an editor led to, brought into sight as it comes. */
@Composable
internal fun BroughtNotice(text: String) {
    val notice = remember { BringIntoViewRequester() }
    Text(text, Modifier.bringIntoViewRequester(notice), color = MaterialTheme.colorScheme.error)
    LaunchedEffect(text) { notice.bringIntoView() }
}

/** "자료구조 녹음 중": the recording's course, and whether it is paused. */
@Composable
fun recordingLine(recording: Recordings.State.Recording, timetable: Campus.Timetable): String {
    val title = timetable.courses.firstOrNull { it.id == recording.courseId }?.title.orEmpty()
    return stringResource(if (recording.paused) R.string.record_paused else R.string.record_recording, title)
}
