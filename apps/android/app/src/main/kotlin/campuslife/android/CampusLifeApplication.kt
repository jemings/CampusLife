package campuslife.android

import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.WorkManager
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.alarm.AlarmSettings
import campuslife.android.campus.Campus
import campuslife.android.capture.Photos
import campuslife.android.capture.ShareCopies
import campuslife.android.capture.Shares
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.CardMaker
import campuslife.android.data.DocumentWriter
import campuslife.android.data.Excerpts
import campuslife.android.data.Handwriting
import campuslife.android.data.HubCopies
import campuslife.android.data.Lectures
import campuslife.android.data.LocalCleanup
import campuslife.android.data.MaterialShelf
import campuslife.android.data.OriginalsGuard
import campuslife.android.data.Recalls
import campuslife.android.data.Review
import campuslife.android.data.SyncStore
import campuslife.android.data.UserData
import campuslife.android.data.afterCommit
import campuslife.android.link.DeviceLink
import campuslife.android.link.GcmSealer
import campuslife.android.link.KeystoreKey
import campuslife.android.link.PairingInput
import campuslife.android.link.PairingVault
import campuslife.android.link.SentSecrets
import campuslife.android.play.AndroidSoundFocus
import campuslife.android.play.OpenSound
import campuslife.android.play.PlatformSound
import campuslife.android.play.Player
import campuslife.android.play.Speaker
import campuslife.android.record.AndroidRecordingClock
import campuslife.android.record.MediaSegmentRecorder
import campuslife.android.record.Recordings
import campuslife.android.record.ServiceRecordCommands
import campuslife.android.settings.LocalSettings
import campuslife.android.sync.HubClient
import campuslife.android.sync.HubClock
import campuslife.android.sync.HubHttp
import campuslife.android.sync.MaterialFiles
import campuslife.android.sync.Pairing
import campuslife.android.sync.SyncEngine
import campuslife.android.sync.SyncRunner
import campuslife.android.sync.SyncSchedule
import campuslife.android.sync.SyncScheduler
import campuslife.android.sync.SyncWorkerFactory
import campuslife.android.sync.WorkManagerSchedule
import campuslife.android.sync.isMetered
import campuslife.android.sync.routes
import campuslife.android.ui.AgendaModel
import campuslife.android.ui.CampusModel
import campuslife.android.ui.CaptureModel
import campuslife.android.ui.CardsModel
import campuslife.android.ui.CitedEvidence
import campuslife.android.ui.HomeModel
import campuslife.android.ui.InboxModel
import campuslife.android.ui.InkSource
import campuslife.android.ui.LecturesModel
import campuslife.android.ui.MaterialsModel
import campuslife.android.ui.PairingModel
import campuslife.android.ui.QuickNoteModel
import campuslife.android.ui.RecordModel
import campuslife.android.ui.SettingsModel
import campuslife.android.ui.Today
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Clock
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import okhttp3.OkHttpClient

class CampusLifeApplication : Application(), Configuration.Provider {
    val graph: AppGraph by lazy { AppGraph(this) }

    /**
     * A recording whose process died is sealed from what it left as a process starts again, whatever started it
     * (decision 13): the service is START_NOT_STICKY, and a new process has no recording going on. The screen shows
     * what was recovered as the list changes.
     */
    override fun onCreate() {
        super.onCreate()
        thread(name = "recording-recovery") {
            try {
                graph.recordings.recover()
            } catch (failure: Exception) {
                // The store cannot be read now; the folders stay for the next process.
                Log.w(TAG, "recordings were not recovered", failure)
            }
        }
    }

    private companion object {
        const val TAG = "CampusLifeApplication"
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(SyncWorkerFactory({ graph.sync }, { graph.schedule }))
            .build()
}

/** The one store of the app and the one link its passes and pairings go through, so passes never overlap. */
class AppGraph(
    private val context: Context,
    /** Deletes the vault's key when the Keystore fails to seal a new pairing with it, so a new one is made (#3 PR8 decision Q2). */
    private val forgetVaultKey: () -> Unit = { KeystoreKey.forget(VAULT_KEY) },
    /** Makes the client every request to the Hub goes through; tests put a fake Hub in it. */
    private val http: () -> OkHttpClient = HubHttp::client,
    /** The time the app reads; tests set it. */
    private val clock: Clock = Clock.systemUTC(),
    /** What plays a recording; tests put one in it that makes no sound. */
    private val openSound: OpenSound = PlatformSound::open,
    /** The key that opens the vault; the Keystore's, kept on this device. */
    private val vaultKey: () -> SecretKey = { KeystoreKey.get(VAULT_KEY) },
) {
    private val begun = AtomicBoolean()

    /**
     * True once, for the first activity of the process: it alone takes what a process before saved, and ends the chance
     * whether or not there was any. A model with nothing in it is no sign of a new process, as one that stored all it had
     * is the same.
     */
    fun beginsProcess(): Boolean = begun.compareAndSet(false, true)

    /** Internal for the tests of the app's own wiring, which set up what a pass finds in the store. */
    internal val db by lazy {
        Room.databaseBuilder(context, CampusLifeDatabase::class.java, DATABASE).addCallback(OriginalsGuard(files)).build()
    }
    private val files by lazy { BlobFiles(File(context.filesDir, BLOBS)) }
    private val client by lazy { http() }

    /** The Hub's clock as each answer of it tells, for a review not to be made that the Hub would refuse (D41). */
    internal val hubClock = HubClock(clock, SystemClock::elapsedRealtime)

    /** The Blobs fetched from the Hub to be opened, apart from the originals in [BLOBS] (#76 decision 5). */
    private val copies by lazy { HubCopies(File(context.filesDir, HUB_COPIES), clock) }
    internal val store by lazy { SyncStore(db, files, clock, copies) }
    private val scheduler by lazy { SyncScheduler(WorkManager.getInstance(context)) }

    /** WorkManager is set up when a schedule first changes, not when the app opens. */
    val schedule: SyncSchedule = WorkManagerSchedule { scheduler }

    /** The vault is kept out of backups: the Keystore key that opens it stays on this device. */
    val link: DeviceLink by lazy {
        DeviceLink(
            PairingVault(File(context.noBackupFilesDir, VAULT), GcmSealer(forgetVaultKey, vaultKey)),
            store,
            schedule,
            Pairing(),
            { HubClient(it.url, it.hubId, it.token, client, hubClock::hear) },
            { SyncEngine(store, it, clock, BuildConfig.VERSION_NAME) },
            BuildConfig.VERSION_NAME,
            passed = {
                alarms.replan()
                cleanUp()
            },
        )
    }

    /**
     * The write seam of user data. Each write is the point that starts the passes again (#3 PR5 review: a stopped
     * periodic pass does not come back from requestSync alone) and plans the alarms again (decision 9).
     */
    val items: UserData by lazy {
        UserData(db) {
            // Alarms go off without a Hub, so they are planned whether or not a pass could be asked for.
            afterCommit(link::wrote)
            alarms.replan()
        }
    }

    /** The write seam of Captures; a file added or a seal starts the passes again, as a write of user data does. */
    val captures: CaptureOutbox by lazy { CaptureOutbox(db, files, clock) { link.wrote() } }

    /** The recordings, kept in app storage as they go so a dead one is sealed from what it left (decision 13). */
    val recordings: Recordings by lazy {
        Recordings(File(context.filesDir, RECORDINGS), Campus(items), captures, { MediaSegmentRecorder(context) }, AndroidRecordingClock(context))
    }

    val record: RecordModel by lazy {
        RecordModel(recordings, ServiceRecordCommands(context), Campus(items), CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    val alarmSettings: AlarmSettings by lazy { AlarmSettings(context.getSharedPreferences(ALARM_SETTINGS, Context.MODE_PRIVATE)) }

    val alarms: AlarmScheduler by lazy { AlarmScheduler(context, { items.items() }, alarmSettings, clock) }

    /** The day the "할 일" list, home and the cards are of: looked at again on one, it is on each. */
    private val today = Today(clock)

    /** The "할 일" tab (#117); a check goes through [items], whose write hook plans the alarms again at once (decision 1). */
    val agenda: AgendaModel by lazy {
        // The list's day turns at once (#117).
        AgendaModel(items, clock, CoroutineScope(SupervisorJob() + Dispatchers.IO), today).also { onTimeSet(it::lookAgain) }
    }

    /** Home (#15 decision 5), and the quick note typed there (decision 6). */
    val home: HomeModel by lazy {
        HomeModel(Campus(items).observe(), agenda, clock, CoroutineScope(SupervisorJob() + Dispatchers.IO)).also { onTimeSet(it::lookAgain) }
    }

    val quickNote: QuickNoteModel by lazy {
        QuickNoteModel({ text -> captures.capture(Origin(OriginType.MANUAL), emptyList(), userNote = text) }, scope)
    }

    /** Runs [look] when the device's clock, date or zone is set while the process lives. */
    private fun onTimeSet(look: () -> Unit) {
        val changes = IntentFilter().apply { for (action in TIME_CHANGES) addAction(action) }
        ContextCompat.registerReceiver(context, TimeSet(look), changes, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** "카드 복습" (#66); a recall queued starts the passes again, as a write of user data does. */
    val cards: CardsModel by lazy {
        CardsModel(Recalls(db, items, store.feed) { link.wrote() }, clock, CoroutineScope(SupervisorJob() + Dispatchers.IO), hubClock, today)
            .also { onTimeSet(it::lookAgain) }
    }

    /** The evidence open over a review of "카드 복습", only of the card whose answer shows (#236 decision 9). */
    val cardCitations: CitedEvidence by lazy { citedEvidence({ cards.state.value.answered }, cards.answers) }

    val campus: CampusModel by lazy {
        CampusModel(Campus(items), alarmSettings, { alarms.replan() }, CoroutineScope(SupervisorJob() + Dispatchers.IO), feed = store.feed)
    }

    val sync: SyncRunner = SyncRunner { unmetered -> link.sync(unmetered || largeAllowed()) }

    /** The settings of this device alone: local copies and large uploads. */
    val settings: LocalSettings by lazy { LocalSettings(context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)) }

    /** Decision 8: originals the Hub holds and backed up go after the retention the user set. */
    val cleanup: LocalCleanup by lazy { LocalCleanup(db, files, clock) { settings.retentionDays } }

    /**
     * The files screens open for a Blob: the original here, else a copy fetched from the paired Hub (#76). A large Blob
     * over a metered network waits for the user's yes, whatever the upload setting says (#76 decision 4).
     */
    val materials: MaterialFiles by lazy {
        MaterialFiles(files, copies, { link.current()?.let { HubClient(it.url, it.hubId, it.token, client, hubClock::hear) } }, metered = ::metered)
    }

    /** "Hub의 자료" in the capture tab; an export writes the original where the user chose, through the system's picker. */
    val materialsModel: MaterialsModel by lazy { materialsModel(MaterialShelf(db).observe()) }

    /** The evidence open in the Inbox (#76 PR3, #236). */
    val citations: CitedEvidence by lazy { citedEvidence() }

    /**
     * The excerpts of web snapshots Inbox evidence cites (#76 PR3), their bodies through [materials]; what they keep is
     * forgotten when the copies are cleared, by the user or by a move to another Hub.
     */
    val excerpts: Excerpts by lazy { Excerpts(materials::open) { copies.clears } }

    /** "강의" (#179); it opens a session's materials in a model of its own. */
    val lectures: LecturesModel by lazy {
        LecturesModel(
            Lectures(db, items, store.feed),
            materials::open,
            MaterialShelf(db)::named,
            player,
            ::materialsModel,
            store.moves,
            CardMaker(db, items, store.feed) { link.wrote() },
            clock,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
    }

    /** The app's one player, whatever destination plays (#236 decision 10); nothing plays while [recordings] records, a paused recording too. */
    val player: Player by lazy {
        val recording = recordings.state.map { it != Recordings.State.Idle }
            .stateIn(CoroutineScope(SupervisorJob() + Dispatchers.IO), SharingStarted.Eagerly, recordings.state.value != Recordings.State.Idle)
        Player(Speaker(openSound, AndroidSoundFocus(context), recording), CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    private fun citedEvidence(cites: () -> String? = { CitedEvidence.ALWAYS }, turns: Flow<*> = emptyFlow<Unit>()): CitedEvidence {
        val shelf = MaterialShelf(db)
        return CitedEvidence(
            Lectures(db, items, store.feed),
            materials::open,
            shelf::named,
            materialsModel(shelf.observe()),
            player,
            store.moves,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            cites,
            turns,
        )
    }

    private fun materialsModel(files: Flow<List<MaterialShelf.Entry>>): MaterialsModel {
        val documents = DocumentWriter(context.contentResolver)
        val shelf = MaterialShelf(db)
        return MaterialsModel(
            files,
            materials::open,
            documents::write,
            documents::discard,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            shelf::named,
            shelf::observeNamed,
            store.moves,
            store.feed,
            InkSource(
                Handwriting(db)::observe,
                materials::overlayHeld,
                materials::overlaySeen,
                materials::overlay,
                materials::clears,
                connectivity().routes(),
            ),
        )
    }

    /** Decision 14: what other apps share and the system file picker gives. */
    val shares: Shares by lazy { Shares(captures) }

    /** Work that outlives every screen and ends with the process: the copies of shares (decision 14). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** A share's copy goes on and is told of when the user has left its screen. */
    val shareCopies: ShareCopies by lazy {
        val main = Handler(Looper.getMainLooper())
        ShareCopies(scope) { said -> main.post { Toast.makeText(context, said, Toast.LENGTH_SHORT).show() } }
    }

    /** D15: photos, into the recording going on or a camera Capture of their own. */
    val photos: Photos by lazy { Photos(captures, recordings, AndroidRecordingClock(context)) }

    /** The Inbox tab (#64); a decision queued starts the passes again, as a write of user data does. */
    val inbox: InboxModel by lazy {
        InboxModel(
            Review(db, ZoneId.of(Campus.DISPLAY_ZONE), store.feed) { link.wrote() },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
    }

    val capture: CaptureModel by lazy {
        CaptureModel(photos, shares, captures.observeRecent(), recordings.state, context.contentResolver, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    val settingsModel: SettingsModel by lazy {
        SettingsModel(
            settings,
            cleanup,
            materials::clear,
            { context.getSystemService(KeyguardManager::class.java).isDeviceSecure },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
    }

    val pairing: PairingModel by lazy {
        val name = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
        PairingModel(
            link,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            PairingInput.deviceName(name),
            SentSecrets(File(context.noBackupFilesDir, SENT_SECRETS)),
        )
    }

    /** D7: over a metered network only if the user said so. */
    private fun largeAllowed(): Boolean = !metered() || settings.largeBlobsOnMetered

    private fun metered(): Boolean = connectivity().isMetered()

    private fun connectivity(): ConnectivityManager = context.getSystemService(ConnectivityManager::class.java)

    /** After each pass, which may have brought backups: a cleanup that fails waits for the next pass, not the sync. */
    private fun cleanUp() {
        try {
            cleanup.auto()
        } catch (failure: Exception) {
            Log.w(TAG, "local copies were not cleaned up", failure)
        }
    }

    companion object {
        const val DATABASE = "campuslife.db"
        const val BLOBS = "blobs"
        const val HUB_COPIES = "hub-copies"
        const val VAULT = "hub-link"
        const val VAULT_KEY = "campuslife.hub-link"
        const val SENT_SECRETS = "pairing-secrets"
        const val SETTINGS = LocalSettings.FILE
        const val ALARM_SETTINGS = "alarm-settings"
        const val RECORDINGS = "recordings"

        /** The user's leave for Blobs over 50 MB to go over a metered network (D7); off by default. */
        const val LARGE_BLOBS_ON_METERED = LocalSettings.LARGE_BLOBS_ON_METERED
        private const val TAG = "AppGraph"
    }
}

private class TimeSet(private val look: () -> Unit) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = look()
}

private val TIME_CHANGES = listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)
