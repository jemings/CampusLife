package campuslife.android.ui

import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import campuslife.android.MainActivity.Destination
import campuslife.android.R

/** What home shows, wherever it comes from. */
data class HomeShown(
    /** Null until it is first read. */
    val board: HomeBoard?,
    val recording: Boolean = false,
    /** Whether the user last refused the microphone "녹음 시작" asks for. */
    val microphoneRefused: Boolean = false,
    /** Null until the link kept on this device is read. */
    val linked: Boolean? = null,
    val toSend: Int = 0,
    val awaiting: Int = 0,
    /** How the last quick note ended; null with nothing to say. */
    val noteKept: Boolean? = null,
)

/** What pressing on home asks for. */
class HomeActions(
    /** "녹음 시작", of the course of the class shown. */
    val onRecord: (courseId: String) -> Unit,
    val onPhoto: () -> Unit,
    val onImport: () -> Unit,
    val onNote: () -> Unit,
    val onOpenItem: (itemId: String) -> Unit,
    val onGo: (Destination) -> Unit,
)

/** Where the app opens (#15 decision 4). */
@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    Text(stringResource(R.string.app_name), modifier.padding(16.dp), style = MaterialTheme.typography.headlineSmall)
}

@Composable
fun HomeScreen(
    layout: AppLayout,
    model: HomeModel,
    record: RecordModel,
    note: QuickNoteModel,
    linked: Boolean?,
    toSend: Int,
    awaiting: Int,
    onPhoto: () -> Unit,
    onImport: (List<Uri>) -> Unit,
    onOpenItem: (itemId: String) -> Unit,
    onGo: (Destination) -> Unit,
    modifier: Modifier = Modifier,
) {
    HomeScreen(modifier)
}

@Composable
fun HomeContent(layout: AppLayout, shown: HomeShown, actions: HomeActions, modifier: Modifier = Modifier) {
    HomeScreen(modifier)
}

const val HOME_LIST = "home-list"
const val HOME_RECORD = "home-record"
