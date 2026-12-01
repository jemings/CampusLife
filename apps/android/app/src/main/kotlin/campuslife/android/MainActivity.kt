package campuslife.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.ui.CampusScreen
import campuslife.android.ui.PairingScreen
import campuslife.android.ui.QrScanner
import campuslife.android.ui.RecordScreen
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
        // A recording whose process died is sealed from what it left (decision 13): START_NOT_STICKY, so it is now.
        thread(name = "recording-recovery") { graph.recordings.recover() }
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        PrimaryTabRow(selectedTabIndex = tab) {
                            Tab(selected = tab == LINK_TAB, onClick = { tab = LINK_TAB }, text = { Text(stringResource(R.string.tab_link)) })
                            Tab(selected = tab == CAMPUS_TAB, onClick = { tab = CAMPUS_TAB }, text = { Text(stringResource(R.string.tab_campus)) })
                            Tab(selected = tab == RECORD_TAB, onClick = { tab = RECORD_TAB }, text = { Text(stringResource(R.string.tab_record)) })
                        }
                        when (tab) {
                            LINK_TAB -> PairingScreen(pairing) { onText -> QrScanner(onText, Modifier.fillMaxSize()) }
                            CAMPUS_TAB -> CampusScreen(graph.campus)
                            else -> RecordScreen(graph.record)
                        }
                    }
                }
            }
        }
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(TAB, tab)
    }

    companion object {
        const val LINK_TAB = 0
        const val CAMPUS_TAB = 1
        const val RECORD_TAB = 2

        /** What the recording's own notification opens: the recording going on. */
        const val ACTION_SHOW_RECORDING = "campuslife.android.action.SHOW_RECORDING"
        private const val TAB = "tab"
        private val RECORDING = setOf(AlarmScheduler.ACTION_RECORD, ACTION_SHOW_RECORDING)

        /** The tab an intent opens: a pre-class notification and a recording's notification open recording. */
        fun tabFor(intent: Intent?): Int = if (intent?.action in RECORDING) RECORD_TAB else LINK_TAB
    }
}
