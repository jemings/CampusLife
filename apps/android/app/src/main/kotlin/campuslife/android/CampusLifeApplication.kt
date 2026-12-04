package campuslife.android

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.WorkManager
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.alarm.AlarmSettings
import campuslife.android.campus.Campus
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.SyncStore
import campuslife.android.data.UserData
import campuslife.android.link.DeviceLink
import campuslife.android.link.GcmSealer
import campuslife.android.link.KeystoreKey
import campuslife.android.link.PairingInput
import campuslife.android.link.PairingVault
import campuslife.android.link.SentSecrets
import campuslife.android.record.AndroidRecordingClock
import campuslife.android.record.MediaSegmentRecorder
import campuslife.android.record.Recordings
import campuslife.android.record.ServiceRecordCommands
import campuslife.android.sync.HubClient
import campuslife.android.sync.HubHttp
import campuslife.android.sync.Pairing
import campuslife.android.sync.SyncEngine
import campuslife.android.sync.SyncRunner
import campuslife.android.sync.SyncSchedule
import campuslife.android.sync.SyncScheduler
import campuslife.android.sync.SyncWorkerFactory
import campuslife.android.sync.WorkManagerSchedule
import campuslife.android.ui.CampusModel
import campuslife.android.ui.PairingModel
import campuslife.android.ui.RecordModel
import java.io.File
import java.time.Clock
import javax.crypto.SecretKey
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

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
    /** The key that opens the vault; the Keystore's, kept on this device. */
    private val vaultKey: () -> SecretKey = { KeystoreKey.get(VAULT_KEY) },
) {
    private val clock: Clock = Clock.systemUTC()
    private val db by lazy { Room.databaseBuilder(context, CampusLifeDatabase::class.java, DATABASE).build() }
    private val files by lazy { BlobFiles(File(context.filesDir, BLOBS)) }
    private val http by lazy { HubHttp.client() }
    private val store by lazy { SyncStore(db, files, clock) }
    private val scheduler by lazy { SyncScheduler(WorkManager.getInstance(context)) }

    /** WorkManager is set up when a schedule first changes, not when the app opens. */
    val schedule: SyncSchedule = WorkManagerSchedule { scheduler }

    /** The vault is kept out of backups: the Keystore key that opens it stays on this device. */
    val link: DeviceLink by lazy {
        DeviceLink(
            PairingVault(File(context.noBackupFilesDir, VAULT), GcmSealer(key = vaultKey)),
            store,
            schedule,
            Pairing(),
            { HubClient(it.url, it.hubId, it.token, http) },
            { SyncEngine(store, it, clock, BuildConfig.VERSION_NAME) },
            BuildConfig.VERSION_NAME,
            passed = { alarms.replan() },
        )
    }

    /**
     * The write seam of user data. Each write is the point that starts the passes again (#3 PR5 review: a stopped
     * periodic pass does not come back from requestSync alone) and plans the alarms again (decision 9).
     */
    val items: UserData by lazy {
        UserData(db) {
            link.wrote()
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

    val campus: CampusModel by lazy {
        CampusModel(Campus(items), alarmSettings, { alarms.replan() }, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    val sync: SyncRunner = SyncRunner { unmetered -> link.sync(unmetered || largeAllowed()) }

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
    private fun largeAllowed(): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true ||
            context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).getBoolean(LARGE_BLOBS_ON_METERED, false)
    }

    companion object {
        const val DATABASE = "campuslife.db"
        const val BLOBS = "blobs"
        const val VAULT = "hub-link"
        const val VAULT_KEY = "campuslife.hub-link"
        const val SENT_SECRETS = "pairing-secrets"
        const val SETTINGS = "sync"
        const val ALARM_SETTINGS = "alarm-settings"
        const val RECORDINGS = "recordings"

        /** The user's leave for Blobs over 50 MB to go over a metered network (D7); off by default. */
        const val LARGE_BLOBS_ON_METERED = "large_blobs_on_metered"
    }
}
