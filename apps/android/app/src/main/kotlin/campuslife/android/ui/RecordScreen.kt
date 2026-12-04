package campuslife.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.record.Recordings
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Recording a lecture (decision 13): the course, then start, pause, resume and stop, and recordings recovered. [onPhoto]
 * opens the camera, whose photos go in the recording going on (D15).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecordScreen(model: RecordModel, modifier: Modifier = Modifier, onPhoto: () -> Unit = {}) {
    val context = LocalContext.current
    val timetable by model.timetable.collectAsState()
    val state by model.state.collectAsState()
    val course by model.course.collectAsState()
    val recovered by model.recovered.collectAsState()
    val unsealed by model.unsealed.collectAsState()
    // The microphone and the recording's notification are asked for as the user taps start, then it starts.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) model.start()
    }
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (val now = state) {
            Recordings.State.Idle -> {
                Text(stringResource(R.string.record_choose_course), style = MaterialTheme.typography.titleMedium)
                if (timetable.courses.isEmpty()) Text(stringResource(R.string.record_no_course))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (each in timetable.courses) {
                        FilterChip(selected = course == each.id, onClick = { model.choose(each.id) }, label = { Text(each.title) })
                    }
                }
                Button(
                    onClick = {
                        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            model.start()
                        } else {
                            ask.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                        }
                    },
                    enabled = timetable.courses.any { it.id == course },
                ) { Text(stringResource(R.string.record_start)) }
            }
            is Recordings.State.Recording -> {
                val title = timetable.courses.firstOrNull { it.id == now.courseId }?.title.orEmpty()
                Text(
                    stringResource(if (now.paused) R.string.record_paused else R.string.record_recording, title),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (now.paused) {
                    OutlinedButton(onClick = model::resume) { Text(stringResource(R.string.record_resume)) }
                } else {
                    OutlinedButton(onClick = model::pause) { Text(stringResource(R.string.record_pause)) }
                }
                Button(onClick = model::stop) { Text(stringResource(R.string.record_stop)) }
                // D15: a photo taken now goes in this recording's Capture.
                OutlinedButton(onClick = onPhoto) { Text(stringResource(R.string.capture_photo)) }
            }
        }
        if (unsealed.isNotEmpty()) {
            HorizontalDivider()
            Text(stringResource(R.string.record_unsealed, unsealed.size), color = MaterialTheme.colorScheme.error)
        }
        if (recovered.isNotEmpty()) {
            HorizontalDivider()
            Text(stringResource(R.string.record_recovered), style = MaterialTheme.typography.titleMedium)
            for (each in recovered) Text(recoveredLine(each, timetable))
            TextButton(onClick = model::dismissRecovered) { Text(stringResource(R.string.record_recovered_seen)) }
        }
    }
}

/** "자료구조 · 2026-03-02 09:00": its course and its start in the display zone (D11). */
private fun recoveredLine(recovered: Recordings.Recovered, timetable: Campus.Timetable): String {
    val title = timetable.courses.firstOrNull { it.id == recovered.courseId }?.title
    val at = recovered.startedAt.atZone(ZoneId.of(Campus.DISPLAY_ZONE)).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
    return listOfNotNull(title, at).joinToString(" · ")
}
