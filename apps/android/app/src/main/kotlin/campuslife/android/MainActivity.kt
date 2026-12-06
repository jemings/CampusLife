package campuslife.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.ui.CampusScreen
import campuslife.android.ui.CaptureScreen
import campuslife.android.ui.DeviceNotSecure
import campuslife.android.ui.EvidenceSources
import campuslife.android.ui.InboxScreen
import campuslife.android.ui.InboxTabLabel
import campuslife.android.ui.PairingScreen
import campuslife.android.ui.QrScanner
import campuslife.android.ui.RecordScreen
import campuslife.android.ui.SettingsScreen
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var tab by mutableIntStateOf(LINK_TAB)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        tab = savedInstanceState?.getInt(TAB) ?: tabFor(intent)
        val graph = (application as CampusLifeApplication).graph
        if (savedInstanceState == null) chooseCourse(intent)
        val pairing = graph.pairing
        pairing.load()
        // A process the system killed, or an exact-alarm permission taken back, leaves no alarms until a plan.
        thread(name = "alarm-plan") { graph.alarms.replan() }
        setContent {
            val settings by graph.settingsModel.state.collectAsState()
            val secure = settings.deviceSecure
            val awaiting by graph.inbox.awaiting.collectAsStateWithLifecycle()
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        // Decision 12: the data is protected at rest only under a screen lock.
                        if (!secure) DeviceNotSecure(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        PrimaryScrollableTabRow(selectedTabIndex = tab) {
                            Tab(selected = tab == LINK_TAB, onClick = { tab = LINK_TAB }, text = { Text(stringResource(R.string.tab_link)) })
                            Tab(selected = tab == CAMPUS_TAB, onClick = { tab = CAMPUS_TAB }, text = { Text(stringResource(R.string.tab_campus)) })
                            Tab(selected = tab == RECORD_TAB, onClick = { tab = RECORD_TAB }, text = { Text(stringResource(R.string.tab_record)) })
                            Tab(selected = tab == CAPTURE_TAB, onClick = { tab = CAPTURE_TAB }, text = { Text(stringResource(R.string.tab_capture)) })
                            Tab(selected = tab == SETTINGS_TAB, onClick = { tab = SETTINGS_TAB }, text = { Text(stringResource(R.string.tab_settings)) })
                            Tab(selected = tab == INBOX_TAB, onClick = { tab = INBOX_TAB }, text = { InboxTabLabel(awaiting) })
                        }
                        LaunchedEffect(tab) {
                            if (tab != CAPTURE_TAB) graph.capture.closeCamera()
                        }
                        // A cited page stays open while another tab shows; Back from it returns to the list's place.
                        val inboxList = rememberLazyListState()
                        when (tab) {
                            LINK_TAB -> PairingScreen(pairing) { onText -> QrScanner(onText, Modifier.fillMaxSize()) }
                            CAMPUS_TAB -> CampusScreen(graph.campus)
                            RECORD_TAB -> RecordScreen(graph.record, onPhoto = ::photoFromRecording)
                            CAPTURE_TAB -> CaptureScreen(graph.capture, graph.materialsModel, onPair = { tab = LINK_TAB }, onSettings = { tab = SETTINGS_TAB })
                            INBOX_TAB -> InboxScreen(
                                graph.inbox,
                                sources = EvidenceSources(
                                    graph.citations,
                                    graph.excerpts::of,
                                    onPair = { tab = LINK_TAB },
                                    onSettings = { tab = SETTINGS_TAB },
                                ),
                                list = inboxList,
                            )
                            else -> SettingsScreen(graph.settingsModel)
                        }
                    }
                }
            }
        }
    }

    /** A screen lock the user set meanwhile, or copies a pass dropped, show as the app comes back. */
    override fun onResume() {
        super.onResume()
        (application as CampusLifeApplication).graph.settingsModel.load()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action in RECORDING) {
            tab = tabFor(intent)
            chooseCourse(intent)
        }
    }

    /** A pre-class notification names its course: the recording screen has it chosen, and the user taps start (D19). */
    private fun chooseCourse(intent: Intent?) {
        intent?.takeIf { it.action == AlarmScheduler.ACTION_RECORD }?.getStringExtra(AlarmScheduler.EXTRA_COURSE_ID)?.let {
            (application as CampusLifeApplication).graph.record.choose(it)
        }
    }

    /**
     * The recording tab's "사진 찍기": the camera, on the capture tab, over whatever that tab shows. Leaving the tab
     * closes it, so coming back never turns it on unasked.
     */
    internal fun photoFromRecording() {
        (application as CampusLifeApplication).graph.capture.openCamera()
        tab = CAPTURE_TAB
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(TAB, tab)
    }

    companion object {
        const val LINK_TAB = 0
        const val CAMPUS_TAB = 1
        const val RECORD_TAB = 2
        const val CAPTURE_TAB = 3
        const val SETTINGS_TAB = 4
        const val INBOX_TAB = 5

        /** What the recording's own notification opens: the recording going on. */
        const val ACTION_SHOW_RECORDING = "campuslife.android.action.SHOW_RECORDING"
        private const val TAB = "tab"
        private val RECORDING = setOf(AlarmScheduler.ACTION_RECORD, ACTION_SHOW_RECORDING)

        /** The tab an intent opens: a pre-class notification and a recording's notification open recording. */
        fun tabFor(intent: Intent?): Int = if (intent?.action in RECORDING) RECORD_TAB else LINK_TAB
    }
}
