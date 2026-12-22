package campuslife.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/** "녹음 시작" wherever it is (#15 decision 18): [tap] as the user taps it, [refused] when they last refused the microphone. */
class RecordStart(val refused: Boolean, val tap: () -> Unit)

/**
 * Runs [start] as the user taps, asking for the microphone and the recording's notification first if need be. They are
 * asked for once per wish, also as the window folds while the system's dialog is up.
 */
@Composable
fun rememberRecordStart(start: () -> Unit): RecordStart {
    val context = LocalContext.current
    var asking by remember { mutableStateOf(false) }
    var refused by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        asking = false
        refused = granted[Manifest.permission.RECORD_AUDIO] != true
        if (!refused) start()
    }
    return RecordStart(refused) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            refused = false
            start()
        } else if (!asking) {
            asking = true
            ask.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
        }
    }
}
