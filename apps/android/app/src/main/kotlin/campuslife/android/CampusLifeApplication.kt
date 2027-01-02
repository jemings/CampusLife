package campuslife.android

import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.DelegatingWorkerFactory
import androidx.work.WorkManager
import campuslife.android.agenda.ItemCreate
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.alarm.AlarmSettings
import campuslife.android.backup.BackupNotesFile
import campuslife.android.backup.BackupWaking
import campuslife.android.backup.BackupWorkerFactory
import campuslife.android.backup.Backups
import campuslife.android.backup.Busy
import campuslife.android.backup.LateBackup
import campuslife.android.backup.Restores
import campuslife.android.backup.deviceName
import campuslife.android.campus.Campus
import campuslife.android.capture.Photos
import campuslife.android.capture.ShareCopies
import campuslife.android.capture.Shares
import campuslife.android.data.Binding
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Captures
import campuslife.android.data.CardMaker
import campuslife.android.data.Deleting
import campuslife.android.data.DocumentWriter
import campuslife.android.data.EveryCommitSynced
import campuslife.android.data.Excerpts
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialFiles
import campuslife.android.data.MaterialShelf
import campuslife.android.data.OwnerDevice
import campuslife.android.data.OwnerMoments
import campuslife.android.data.Recalls
import campuslife.android.data.Review
import campuslife.android.data.Staging
import campuslife.android.data.StoreFolder
import campuslife.android.data.Trace
import campuslife.android.data.Trash
import campuslife.android.data.UnnamedOriginals
import campuslife.android.data.UserData
import campuslife.android.github.ConnectionFile
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubGround
import campuslife.android.github.ReleasedGround
import campuslife.android.github.Unhurried
import campuslife.android.keys.Shortcuts
import campuslife.android.keys.keptShortcuts
import campuslife.android.play.AndroidSoundFocus
import campuslife.android.play.OpenSound
import campuslife.android.play.PlatformSound
import campuslife.android.play.Player
import campuslife.android.play.Speaker
import campuslife.android.record.AndroidRecordingClock
import campuslife.android.record.MediaSegmentRecorder
import campuslife.android.record.Recordings
import campuslife.android.record.ServiceRecordCommands
import campuslife.android.search.sharedWords
import campuslife.android.ui.AgendaModel
import campuslife.android.ui.BackupCopying
import campuslife.android.ui.BackupModel
import campuslife.android.ui.BindingModel
import campuslife.android.ui.CampusModel
import campuslife.android.ui.CaptureModel
import campuslife.android.ui.CardsModel
import campuslife.android.ui.CitedEvidence
import campuslife.android.ui.DeletingModel
import campuslife.android.ui.EvidenceModel
import campuslife.android.ui.HomeModel
import campuslife.android.ui.InboxModel
import campuslife.android.ui.ItemCreator
import campuslife.android.ui.LecturesModel
import campuslife.android.ui.MaterialsModel
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.android.ui.QuickNoteModel
import campuslife.android.ui.RecordModel
import campuslife.android.ui.RenamingModel
import campuslife.android.ui.RestoreModel
import campuslife.android.ui.SearchDetails
import campuslife.android.ui.SearchModel
import campuslife.android.ui.SettingsModel
import campuslife.android.ui.StockModel
import campuslife.android.ui.Today
import campuslife.android.ui.TrashModel
import campuslife.wire.EntityName
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class CampusLifeApplication : Application(), Configuration.Provider {
    val graph: AppGraph by lazy { AppGraph(this) }

    /** The [Upkeep] the start of the process has done, which a test waits for. */
    internal lateinit var starting: Thread
        private set

    /** Whatever starts the process has the [Upkeep] done, and WorkManager keeps to do it daily, so no screen has to open for it. */
    override fun onCreate() {
        super.onCreate()
        // The process a PDF is drawn in (PdfService) may read none of what is looked after here.
        if (Process.isIsolated()) return
        starting = thread(name = "upkeep") {
            graph.upkeep.run()
            try {
                UpkeepWorker.keepDaily(WorkManager.getInstance(this))
            } catch (failure: Exception) {
                Log.w(TAG, "no daily upkeep was asked for; the next start asks again", failure)
            }
            graph.backUpChanges()
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(
            DelegatingWorkerFactory().apply {
                addFactory(UpkeepWorkerFactory { graph.upkeep })
                addFactory(BackupWorkerFactory { graph.backups })
            },
        ).build()

    private companion object {
        const val TAG = "CampusLifeApplication"
    }
}

/** The one store of the app and what works on it. */
class AppGraph(
    private val context: Context,
    /** The time the app reads; tests set it. */
    val clock: Clock = Clock.systemUTC(),
    /** What plays a recording; tests put one in it that makes no sound. */
    private val openSound: OpenSound = PlatformSound::open,
    /** How long the phone has run since it started, in ms; tests set it. */
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    /** What the connection to GitHub stands on; tests put theirs in its place. */
    private val gitHub: GitHubGround = ReleasedGround(context),
    /** Ends this process and has another begin, which finds the database that was put in the place of this one. */
    private val beginAnew: () -> Unit = { beginAnew(context) },
) {
    private val begun = AtomicBoolean()

    /**
     * True once, for the first activity of the process: it alone takes what a process before saved, and ends the chance
     * whether or not there was any. A model with nothing in it is no sign of a new process, as one that stored all it had
     * is the same.
     */
    fun beginsProcess(): Boolean = begun.compareAndSet(false, true)

    private val store by lazy { StoreFolder(File(context.filesDir, STORE), File(context.filesDir, DAMAGED_STORES), File(context.filesDir, REPLACED_STORES), clock) }

    /** Internal for the tests of the app's own wiring, which set up what it finds in the store. */
    internal val db by lazy {
        Room.databaseBuilder(context, CampusLifeDatabase::class.java, store.database.path)
            .openHelperFactory(store.openHelperFactory())
            .addCallback(EveryCommitSynced)
            .build()
    }
    private val files by lazy { BlobFiles(File(context.filesDir, BLOBS)) }

    /** This phone as the owner of the data (D50). */
    val owner: OwnerDevice by lazy { OwnerDevice(db, files, clock, elapsed, store::originalsReplaced) }

    /** The recordings and photos a process that died left come first: the user looks for them as the app opens. */
    val upkeep: Upkeep by lazy {
        Upkeep(
            listOf(
                "what goes with other rows" to { store.onArrival(::begunAnew) },
                "taking in the recordings left" to { recordings.recover() },
                "taking in the photos left" to { photos.recover() },
                "the look at what goes for good" to {
                    owner.look()
                    forgetWords()
                },
                "the daily backup" to { waking?.daily() },
                "the look for a backup" to { backups?.tellIfLate() },
            ),
        )
    }

    /** Lets go of what the process before kept of its rows outside the database, where these took their place (D60). */
    private fun begunAnew(isRestored: Boolean) {
        recordings.dismissRecovered()
        alarms.replan()
        runBlocking { restore?.begun(isRestored) }
    }

    /** Which rows there are: the epoch they began with as they were restored, and nothing for those that began on this phone. What a screen saved of others is of no use. */
    val rows: String by lazy { store.origin()?.epoch.orEmpty() }

    /** The write seam of user data; each write plans the alarms again (decision 9). */
    val items: UserData by lazy { UserData(owner) { alarms.replan() } }

    /** The write seam of Captures. */
    val captures: Captures by lazy { Captures(owner, files, clock) }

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

    private val review: Review by lazy { Review(owner, files) }

    /** The "할 일" tab (#117); a check goes through [items], whose write hook plans the alarms again at once (decision 1). */
    val agenda: AgendaModel by lazy {
        // The list's day turns at once (#117).
        AgendaModel(items, clock, CoroutineScope(SupervisorJob() + Dispatchers.IO), today, review::beyondBody).also {
            onTimeSet(it::lookAgain)
            forgets += { it.creator.forget(::hasItem) }
            forgets += { it.editor.forget(::hasItem) }
        }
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

    /** "카드 복습" (#66). */
    val cards: CardsModel by lazy {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writer = ItemCreator(items::createAll, scope, blank = ItemCreate.CARD, hasCourse = agenda::hasCourse)
        CardsModel(Recalls(owner, items), clock, scope, writer, today).also {
            onTimeSet(it::lookAgain)
            forgets += { writer.forget(::hasItem) }
        }
    }

    /** The evidence open over a review of "카드 복습", only of the card whose answer shows (#236 decision 9). */
    val cardCitations: CitedEvidence by lazy { citedEvidence({ cards.state.value.answered }, cards.answers) }

    val campus: CampusModel by lazy {
        CampusModel(Campus(items), alarmSettings, { alarms.replan() }, CoroutineScope(SupervisorJob() + Dispatchers.IO), thrown = trash::thrown)
            .also { forgets += { it.forget(::hasItem) } }
    }

    /** The files screens open for a Blob: the original here. */
    val materials: MaterialFiles by lazy { MaterialFiles(files) }

    /** "자료" in the capture tab. */
    val stock: StockModel by lazy(::stockModel)

    private fun stockModel(): StockModel {
        val lectures = Lectures(db, items)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return StockModel(lectures.observeStock(), lectures, materials::open, MaterialShelf(db)::named, materialsModel(MaterialShelf(db).observe()), player, scope)
            .also { forgetsMaterial(it.evidence) }
    }

    /** The evidence open in the Inbox (#76 PR3, #236). */
    val citations: CitedEvidence by lazy { citedEvidence() }

    /** The excerpts of web snapshots Inbox evidence cites (#76 PR3), their bodies through [materials]. */
    val excerpts: Excerpts by lazy { Excerpts(materials::open) }

    /** The originals no row names, on "설정". One closes as a row names it again, or as it is deleted. */
    val unnamed: StockModel by lazy {
        val originals = UnnamedOriginals(owner, files)
        val stock = originals.observe()
        val opener = materialsModel(stock.map { it.files }, originals::named, originals::observeHeld)
        StockModel(stock, Lectures(db, items), materials::open, originals::named, opener, player, CoroutineScope(SupervisorJob() + Dispatchers.IO))
            .also { forgetsMaterial(it.evidence) }
    }

    /** The search, over every destination. */
    val search: SearchModel by lazy {
        SearchModel({ db.cache().observeSearchRows() }, CoroutineScope(SupervisorJob() + Dispatchers.Default), searchDetails) { sharedWords(files, it) }
    }

    /** What is open in the search, with lectures and things of its own: those open on their destinations stay. */
    val searchDetails: SearchDetails by lazy { SearchDetails(agenda, lecturesModel(), stockModel(), scope) }

    /** One for all screens that bind, so that what was bound on one can be taken back on the next. */
    val binding: BindingModel by lazy {
        BindingModel(Binding(owner, items), Lectures(db, items).observeList(), clock, CoroutineScope(SupervisorJob() + Dispatchers.IO))
            .also { forgets += { it.forget(::hasItem) } }
    }

    /** One for all screens that throw an Item away, and "휴지통". */
    val trash: TrashModel by lazy {
        TrashModel(items, Trash(owner) { forgetWords(); alarms.replan() }, clock, CoroutineScope(SupervisorJob() + Dispatchers.IO))
            .also { forgets += { it.forget(::hasItem) } }
    }

    /** One for all screens that name a lecture or a file. */
    val renaming: RenamingModel by lazy {
        RenamingModel(items, CoroutineScope(SupervisorJob() + Dispatchers.IO)).also { forgets += it::forgetGone }
    }

    /** One for all screens that show an original. "설정" counts those no row names. */
    val deleting: DeletingModel by lazy {
        DeletingModel(Deleting(owner, ::clear), CoroutineScope(SupervisorJob() + Dispatchers.IO), deleted = settingsModel::load)
    }

    /** What each model made so far that keeps words, typed or shown, of a thing does as that thing may be gone for good. */
    private val forgets = CopyOnWriteArrayList<() -> Unit>()

    /** The key of an original no row names, which is its sha256 ([UnnamedOriginals]). */
    private val sha256 = Regex("[0-9a-f]{64}")

    /** Has every model let go of the words of what is gone for good, which would be saved with the screen too. */
    private fun forgetWords() = forgets.forEach { it() }

    /** Whether the Item [id] is here, in the trash or not. */
    private fun hasItem(id: String): Boolean = db.cache().get(EntityName.ITEM.value, id) != null

    /** Whether the material open under [key] is deleted: its Attachment is gone, or no row names the Blob it is of. */
    private fun isGone(key: String): Boolean {
        val blob = Subject.Cited.blobOf(key) ?: key.takeIf(sha256::matches) ?: return db.cache().get(EntityName.ATTACHMENT.value, key) == null
        return !owner.isNamed(blob) && !owner.isUnnamed(blob)
    }

    private fun forgetsMaterial(evidence: EvidenceModel) {
        forgets += { evidence.forget(::isGone) }
    }

    /** Empties [trace] of what is [gone]; those of the store the owner has emptied. */
    private fun clear(trace: Trace, gone: Deleting.Gone): Unit = when (trace) {
        Trace.RECORDING_FOLDER -> recordings.forget(gone.recordings, gone.originals)
        Trace.PHOTO_FOLDER -> photos.forget(gone.originals)
        Trace.ROWS, Trace.OUTBOX, Trace.FILE, Trace.DATABASE_FILE -> Unit
        Trace.EXCERPTS -> excerpts.clear()
        Trace.SEARCH -> search.forget()
        Trace.FORMS -> forgetWords()
        Trace.NOTIFICATIONS -> alarms.replan()
    }

    /** "강의" (#179); it opens a session's materials in a model of its own. */
    val lectures: LecturesModel by lazy(::lecturesModel)

    private fun lecturesModel() = LecturesModel(
        Lectures(db, items),
        materials::open,
        MaterialShelf(db)::named,
        player,
        ::materialsModel,
        CardMaker(owner, items),
        clock,
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ).also {
        forgets += { it.forgetGone(::hasItem) }
        forgetsMaterial(it.evidence)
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
            Lectures(db, items),
            materials::open,
            shelf::named,
            materialsModel(shelf.observe()),
            player,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            cites,
            turns,
        ).also { forgetsMaterial(it.evidence) }
    }

    private val documents by lazy { DocumentWriter(context.contentResolver) }

    /** What opens the originals of [files], as long as each is [held]; an export writes one where the user chose, through the system's picker. */
    private fun materialsModel(
        files: Flow<List<MaterialShelf.Entry>>,
        named: (sha256: String) -> MaterialShelf.Named = MaterialShelf(db)::named,
        held: (sha256: String) -> Flow<Boolean> = MaterialShelf(db)::observeNamed,
    ): MaterialsModel {
        return MaterialsModel(
            files,
            materials::open,
            documents::write,
            documents::discard,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            named,
            held,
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
    val photos: Photos by lazy { Photos(captures, recordings, AndroidRecordingClock(context), File(context.filesDir, PHOTOS)) }

    /** The Inbox tab (#64). */
    val inbox: InboxModel by lazy { InboxModel(review, CoroutineScope(SupervisorJob() + Dispatchers.IO)).also { forgets += it::forgetGone } }

    val capture: CaptureModel by lazy {
        CaptureModel(photos, shares, captures.observeRecent(), recordings.state, context.contentResolver, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    /** The keys each act has (D59), with what the user changed (D61). */
    val shortcuts: Shortcuts by lazy { keptShortcuts(context.getSharedPreferences(SHORTCUTS, Context.MODE_PRIVATE)) }

    val settingsModel: SettingsModel by lazy {
        SettingsModel(
            { context.getSystemService(KeyguardManager::class.java).isDeviceSecure },
            {
                // Damage is found as the database opens.
                owner.identity()
                store.damaged()
            },
            store::markRead,
            { owner.unnamed().size },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            replaced = store::replaced,
        )
    }

    /** The user's connection to GitHub (#312); null in an app that has no secret to ask GitHub with. Nothing of it reaches the network before the user connects. */
    private val connection: GitHubConnection? by lazy {
        gitHub.secret()?.let { secret ->
            val file = ConnectionFile(File(context.noBackupFilesDir, GITHUB), gitHub.sealer)
            GitHubConnection(Unhurried(gitHub.http, elapsed), file, secret, clock)
        }
    }

    private val moments by lazy { OwnerMoments(owner) }

    /** Whether nothing was written here yet, so that "데이터 복원" is what a user may have come for. */
    val isNew: Flow<Boolean> by lazy { moments.observeChangeSeq().map { it == null || it == 0L } }

    /** The backups of the rows. */
    val backups: Backups? by lazy {
        connection?.let { Backups(it, moments, BackupNotesFile(File(context.noBackupFilesDir, BACKUP_NOTES)), clock, elapsed, { deviceName(context) }, LateBackup(context), store::origin) }
    }

    private val waking: BackupWaking? by lazy {
        connection?.let { BackupWaking({ WorkManager.getInstance(context) }, it, moments, backups!!, clock) }
    }

    /** Has the changes from now on backed up, for as long as the process lives. */
    fun backUpChanges() {
        val waking = waking ?: return
        scope.launch {
            try {
                waking.follow()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.w(TAG, "the changes are no longer followed; the daily backup takes them along", failure)
            }
        }
    }

    /** "데이터 백업". */
    val backup: BackupModel? by lazy {
        connection?.let { BackupModel(it, CoroutineScope(SupervisorJob() + Dispatchers.IO), BackupCopying(backups!!, waking!!)) }
    }

    /** "데이터 복원". */
    val restore: RestoreModel? by lazy {
        connection?.let {
            val restores = Restores(it, backups!!, owner, store, Staging(context, store::staging), ::busy, beginAnew, elapsed)
            RestoreModel(restores, CoroutineScope(SupervisorJob() + Dispatchers.IO))
        }
    }

    /** What the end of the process would cut off: everything that is written outside a transaction of the database. */
    private fun busy(): Busy? = when {
        recordings.state.value != Recordings.State.Idle -> Busy.RECORDING
        photos.isTaking || files.isCopying || documents.isWriting -> Busy.WRITING
        else -> null
    }

    companion object {
        /** The connection to GitHub, in the folder that no backup takes along. */
        const val GITHUB = "github-connection"

        /** How the backups stand, beside it. */
        const val BACKUP_NOTES = "backup-notes"
        private const val TAG = "AppGraph"

        /** The folder of the database and its -wal and -shm, and nothing else of the app's. */
        const val STORE = "owner"
        const val DAMAGED_STORES = "damaged-owner"
        const val REPLACED_STORES = "replaced-owner"
        const val BLOBS = "blobs"
        const val PHOTOS = "photos"
        const val RECORDINGS = "recordings"
        const val SHORTCUTS = "shortcuts"
        const val ALARM_SETTINGS = "alarm-settings"
    }
}

/** Has the system open the app anew on "데이터 복원", and ends the process. What it was writing to the database then is not written. */
private fun beginAnew(context: Context) {
    try {
        context.startActivity(Intent.makeRestartActivityTask(ComponentName(context, MainActivity::class.java)).setAction(MainActivity.ACTION_SHOW_RESTORE))
    } finally {
        Process.killProcess(Process.myPid())
    }
}

private class TimeSet(private val look: () -> Unit) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = look()
}

private val TIME_CHANGES = listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)
