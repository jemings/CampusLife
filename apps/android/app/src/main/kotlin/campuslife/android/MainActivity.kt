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
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var tab by mutableIntStateOf(LINK_TAB)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        tab = savedInstanceState?.getInt(TAB) ?: tabFor(intent)
        val graph = (application as CampusLifeApplication).graph
        val pairing = graph.pairing
        pairing.load()
        // A process the system killed, or an exact-alarm permission taken back, leaves no alarms until a plan.
        thread(name = "alarm-plan") { graph.alarms.replan() }
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        PrimaryTabRow(selectedTabIndex = tab) {
                            Tab(selected = tab == LINK_TAB, onClick = { tab = LINK_TAB }, text = { Text(stringResource(R.string.tab_link)) })
                            Tab(selected = tab == CAMPUS_TAB, onClick = { tab = CAMPUS_TAB }, text = { Text(stringResource(R.string.tab_campus)) })
                        }
                        when (tab) {
                            LINK_TAB -> PairingScreen(pairing) { onText -> QrScanner(onText, Modifier.fillMaxSize()) }
                            else -> CampusScreen(graph.campus)
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == AlarmScheduler.ACTION_RECORD) tab = tabFor(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(TAB, tab)
    }

    companion object {
        const val LINK_TAB = 0
        const val CAMPUS_TAB = 1
        const val RECORD_TAB = 2
        private const val TAB = "tab"

        /** The tab an intent opens: a pre-class notification opens terms and courses until PR7 brings recording. */
        fun tabFor(intent: Intent?): Int = if (intent?.action == AlarmScheduler.ACTION_RECORD) CAMPUS_TAB else LINK_TAB
    }
}
