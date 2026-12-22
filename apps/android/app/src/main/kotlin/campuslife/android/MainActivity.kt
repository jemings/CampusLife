package campuslife.android

import android.content.Intent
import android.os.Bundle
import androidx.annotation.StringRes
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.ui.AgendaScreen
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
    private var tab by mutableStateOf(Destination.LINK)

    /** The tab shown, for the tests of what an intent or a restore opens. */
    internal val shown: Destination get() = tab

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        tab = savedInstanceState?.getString(DESTINATION)?.let(::destinationNamed) ?: tabFor(intent)
        val graph = (application as CampusLifeApplication).graph
        if (savedInstanceState == null) {
            chooseCourse(intent)
            showItem(intent)
        } else {
            // The Item open is the model's, which a process the system killed lost: the saved id opens it again.
            savedInstanceState.getString(OPEN_ITEM)?.takeIf(UUID::matches)?.let(graph.agenda::open)
        }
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
                        PrimaryScrollableTabRow(selectedTabIndex = tab.ordinal) {
                            for (destination in Destination.entries) {
                                Tab(
                                    selected = tab == destination,
                                    onClick = { tab = destination },
                                    text = { if (destination == Destination.INBOX) InboxTabLabel(awaiting) else Text(stringResource(destination.label)) },
                                )
                            }
                        }
                        LaunchedEffect(tab) {
                            if (tab != Destination.CAPTURE) graph.capture.closeCamera()
                            // Another tab ends "되돌리기" (#117 decision 4); a screen made again on this one keeps it.
                            if (tab != Destination.AGENDA) graph.agenda.leave()
                        }
                        // A cited page stays open while another tab shows; Back from it returns to the list's place.
                        val inboxList = rememberLazyListState()
                        when (tab) {
                            Destination.LINK -> PairingScreen(pairing) { onText -> QrScanner(onText, Modifier.fillMaxSize()) }
                            Destination.CAMPUS -> CampusScreen(graph.campus)
                            Destination.RECORD -> RecordScreen(graph.record, onPhoto = ::photoFromRecording)
                            Destination.CAPTURE -> CaptureScreen(
                                graph.capture,
                                graph.materialsModel,
                                onPair = { tab = Destination.LINK },
                                onSettings = { tab = Destination.SETTINGS },
                            )
                            Destination.SETTINGS -> SettingsScreen(graph.settingsModel)
                            Destination.INBOX -> InboxScreen(
                                graph.inbox,
                                sources = EvidenceSources(
                                    graph.citations,
                                    graph.excerpts,
                                    onPair = { tab = Destination.LINK },
                                    onSettings = { tab = Destination.SETTINGS },
                                ),
                                list = inboxList,
                                onOpenItem = ::openItem,
                            )
                            Destination.AGENDA -> AgendaScreen(graph.agenda)
                            Destination.HOME -> Unit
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

    /** Public so a test hands it an intent as the system does when a notification is tapped while the app runs. */
    public override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action in RECORDING || intent.action == AlarmScheduler.ACTION_SHOW_ITEM) {
            tab = tabFor(intent)
            chooseCourse(intent)
            showItem(intent)
        }
    }

    /** A reminder's notification names its Item: the "할 일" tab shows it, or that this device does not have it (#117 decision 8). */
    private fun showItem(intent: Intent?) {
        itemFor(intent)?.let { (application as CampusLifeApplication).graph.agenda.open(it) }
    }

    /** An accepted Inbox card's Item, on the "할 일" tab (#117, #64). */
    internal fun openItem(itemId: String) {
        (application as CampusLifeApplication).graph.agenda.open(itemId)
        tab = Destination.AGENDA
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
        tab = Destination.CAPTURE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DESTINATION, tab.name)
        (application as CampusLifeApplication).graph.agenda.openItem.value?.let { outState.putString(OPEN_ITEM, it) }
    }

    /**
     * The tabs, in the order they show. The one shown is kept by name, not by place, so a tab added between two releases
     * does not move what a restored screen shows (#117, #15).
     */
    enum class Destination(@param:StringRes val label: Int) {
        LINK(R.string.tab_link),
        CAMPUS(R.string.tab_campus),
        RECORD(R.string.tab_record),
        CAPTURE(R.string.tab_capture),
        SETTINGS(R.string.tab_settings),
        INBOX(R.string.tab_inbox),
        AGENDA(R.string.tab_agenda),
        HOME(R.string.tab_home),
    }

    companion object {
        /** What the recording's own notification opens: the recording going on. */
        const val ACTION_SHOW_RECORDING = "campuslife.android.action.SHOW_RECORDING"
        private const val DESTINATION = "destination"
        private const val OPEN_ITEM = "open_item"
        private val RECORDING = setOf(AlarmScheduler.ACTION_RECORD, ACTION_SHOW_RECORDING)
        private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /**
         * The tab an intent opens: a pre-class notification and a recording's notification open recording, a reminder's
         * the "할 일" tab.
         */
        fun tabFor(intent: Intent?): Destination = when (intent?.action) {
            in RECORDING -> Destination.RECORD
            AlarmScheduler.ACTION_SHOW_ITEM -> Destination.AGENDA
            else -> Destination.LINK
        }

        /** The Item a reminder's notification names, read once here; null for another intent or an id that is no UUID. */
        fun itemFor(intent: Intent?): String? =
            intent?.takeIf { it.action == AlarmScheduler.ACTION_SHOW_ITEM }?.getStringExtra(AlarmScheduler.EXTRA_ITEM_ID)?.takeIf(UUID::matches)

        /** The tab saved under [name]; null for a name this build does not have. */
        fun destinationNamed(name: String): Destination? = Destination.entries.firstOrNull { it.name == name }
    }
}
