package campuslife.android.backup

import android.util.Log
import campuslife.android.data.Origin
import campuslife.android.data.OwnerMoments
import campuslife.android.github.Chosen
import campuslife.android.github.Connection
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Paced
import campuslife.android.github.chosen
import java.io.IOException
import java.time.Clock
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The repository that is backed up to now: the chosen one, unless another was asked for and may still come (D56). */
val Connection?.backsUpTo: Chosen? get() = (this as? Connection.Connected)?.takeIf { it.wish == null }?.chosen

/** How the backup stands, for the screens. [waits] is how many rows are other than in the last one. */
data class BackupNow(val notes: BackupNotes, val waits: Int, val under: Under?) {
    /** One is being made, and [sent] of [all] its files are at GitHub. */
    data class Under(val sent: Int, val all: Int)
}

/** What is known of the last backup, also where the phone has no repository. */
sealed interface LastBackup {
    data class Made(val backup: Backup, val isLate: Boolean) : LastBackup

    /** There is none; [hadOne] is that there is one of before in another repository. */
    data class None(val hadOne: Boolean) : LastBackup

    /** It is in a repository that the user has ended the connection to, or may be, where that is not [isCertain]. */
    data class Apart(val isCertain: Boolean) : LastBackup

    /** What the repository holds was not seen. [isLookedFor] is that the next backup looks, and nobody has to do something before. */
    data class Unknown(val isLookedFor: Boolean) : LastBackup
}

/** Tells the user that there was no backup for long. */
interface LateNotice {
    /** False when it could not, as the user lets the app show no notification. */
    fun tell(): Boolean

    /** It is no longer so. */
    fun over()
}

/** The backups of the rows to the repository of [connection] (#312). One is made at a time, and what becomes of each is kept in [file]. */
class Backups(
    private val connection: GitHubConnection,
    private val moments: OwnerMoments,
    private val file: BackupNotesFile,
    private val clock: Clock,
    private val elapsed: () -> Long,
    private val deviceName: () -> String,
    private val notice: LateNotice,
    /** Where the rows were restored from. */
    private val origin: () -> Origin? = { null },
    private val sleep: (ms: Long) -> Unit = Thread::sleep,
) {
    private val one = Mutex()
    private val lock = Any()
    private val kept = MutableStateFlow<BackupNotes?>(null)
    private val under = MutableStateFlow<BackupNow.Under?>(null)

    /** What came of a [run]. */
    enum class Ran {
        /** There is nothing more to do until something changes, or the user does something. */
        ENDED,

        /** It may go better in a while. */
        AGAIN,
    }

    /** How the backup to the chosen repository stands, again as anything of it changes; null without one. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observe(): Flow<BackupNow?> = connection.state.flatMapLatest { now ->
        val chosen = now?.chosen ?: return@flatMapLatest flowOf(null)
        notes(chosen)
        kept.flatMapLatest { notes ->
            if (notes == null) flowOf(null) else combine(moments.observeChangedSince(notes.last?.epoch, notes.last?.changeSeq ?: 0), under) { waits, under -> BackupNow(notes, waits, under) }
        }
    }

    /** What is known of the last backup, again as that changes; null until the connection is read. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeLast(): Flow<LastBackup?> = connection.state.flatMapLatest { now ->
        if (now == null) return@flatMapLatest flowOf(null)
        val chosen = now.chosen ?: return@flatMapLatest flowOf(apart(synchronized(lock) { file.before() }))
        notes(chosen)
        kept.map { notes ->
            when {
                notes == null -> null
                notes.last != null -> LastBackup.Made(notes.last, notes.late)
                notes.holdsNone -> LastBackup.None(hadOne = notes.before != Before.NONE)
                else -> LastBackup.Unknown(isLookedFor = notes.halt.isPassing)
            }
        }.distinctUntilChanged()
    }

    private fun apart(before: Before): LastBackup = if (before == Before.NONE) LastBackup.None(hadOne = false) else LastBackup.Apart(isCertain = before == Before.ONE)

    /** What is known of the backups to [chosen]. */
    fun notes(chosen: Chosen): BackupNotes = synchronized(lock) {
        val id = chosen.repository.id
        kept.value?.takeIf { it.repository == id } ?: run {
            val origin = origin()
            (file.read(id)?.takeIf { it.store == origin?.epoch } ?: anew(id, origin)).also(::keep)
        }
    }

    /** What was known of the backups of other rows says nothing of these. Rows that were restored go on from the commit they are of (D24). */
    private fun anew(repository: Long, origin: Origin?): BackupNotes {
        notice.over()
        val over = origin?.takeIf { it.repository == repository }?.commit
        return BackupNotes(repository, countedFrom = clock.millis(), store = origin?.epoch, before = file.before(), over = over)
    }

    /** Runs [work] while no backup is made. */
    suspend fun <T> alone(work: suspend () -> T): T = one.withLock { work() }

    /** The notes on [repository], if it is still that one which is backed up to. */
    private fun of(repository: Long): BackupNotes? = kept.value?.takeIf { it.repository == repository }

    /** Has [change] made of the notes on [repository], if it is still that one which is backed up to. */
    private fun change(repository: Long, change: (BackupNotes) -> BackupNotes) {
        synchronized(lock) { of(repository)?.let(change)?.let(::keep) }
    }

    private fun keep(notes: BackupNotes) {
        kept.value = notes
        try {
            file.write(notes)
        } catch (failure: IOException) {
            Log.w(TAG, "how the backup stands was not stored", failure)
        }
    }

    /** The connection was ended by the user: what was known goes with it. */
    fun forget() = synchronized(lock) {
        if (kept.value != null) notice.over()
        kept.value = null
        try {
            file.forget()
        } catch (failure: IOException) {
            Log.w(TAG, "how the backup stood is still there", failure)
        }
    }

    /** There is a repository to back up to again: what is there now is tried, whatever came of the last try. */
    fun beginAnew(chosen: Chosen) {
        notes(chosen)
        change(chosen.repository.id) { it.copy(triedSeq = null) }
    }

    /** The user saw the backup [commit], and chose that this phone goes on from it. */
    fun goOnFrom(commit: String) {
        val chosen = connection.now().backsUpTo ?: return
        notes(chosen)
        // Of what was tried nothing holds any more: this is backed up also if the process dies before the press that follows.
        change(chosen.repository.id) { if ((it.halt as? Halt.Asks)?.commit == commit) it.copy(over = commit, halt = null, triedSeq = null) else it }
    }

    /** From when on the present changes wait, which this writes down as the first of them comes. */
    fun waitsSince(chosen: Chosen): Long {
        notes(chosen)
        val now = clock.millis()
        change(chosen.repository.id) { if (it.waitsSince == null || it.waitsSince > now) it.copy(waitsSince = now) else it }
        return notes(chosen).waitsSince ?: now
    }

    /** Makes a backup, if there is a repository for it. It may be cancelled between two requests, and the next goes on from there. */
    suspend fun run(): Ran = one.withLock {
        withContext(Dispatchers.IO) {
            val held = connection.held()
            val chosen = try {
                held.now().backsUpTo
            } catch (_: GitHubTrouble.Ended) {
                null
            } ?: return@withContext Ran.ENDED
            val id = chosen.repository.id
            val notes = notes(chosen)
            val begun = clock.millis()
            if (notes.quiet != null && begun in notes.quiet.from until notes.quiet.until) return@withContext halted(id, Halt.Passing.LIMITED)
            under.value = BackupNow.Under(0, 0)
            try {
                val seq = moments.observeChangeSeq().first() ?: 0
                change(id) { it.copy(triedSeq = seq, triedAt = begun, waitsSince = null, quiet = null, halt = Halt.Passing.INTERRUPTED) }
                val approval = Paced(held, elapsed, sleep) {
                    ensureActive()
                    // It belongs to this repository: the change of the connection has another backup asked for.
                    if (held.now().backsUpTo?.repository?.id != id) throw GitHubTrouble.Ended()
                }
                val run = BackupRun(
                    approval, moments::read, clock::instant, deviceName(), over = of(id)?.over,
                    partial = { of(id)?.partial },
                    keep = { partial -> change(id) { it.copy(partial = partial) } },
                    tell = { sent, all -> under.value = BackupNow.Under(sent, all) },
                    seen = { holdsNone -> if (of(id)?.holdsNone != holdsNone) change(id) { it.copy(holdsNone = holdsNone) } },
                )
                when (val end = run.run()) {
                    is BackupRun.End.Made -> made(id, end.backup)
                    is BackupRun.End.Halted -> halted(id, end.why)
                }
            } catch (trouble: GitHubTrouble) {
                troubled(id, trouble)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // Its message may hold what a row says.
                Log.w(TAG, "a backup failed: ${failure.javaClass.simpleName} at ${failure.stackTrace.firstOrNull()}")
                halted(id, Halt.Stopped.FAILED)
            } finally {
                under.value = null
            }
        }
    }

    private fun made(repository: Long, backup: Backup): Ran {
        change(repository) { BackupNotes(repository, countedFrom = clock.millis(), store = it.store, last = backup, triedSeq = backup.changeSeq, triedAt = it.triedAt, waitsSince = it.waitsSince) }
        notice.over()
        return Ran.ENDED
    }

    private fun halted(repository: Long, why: Halt): Ran {
        change(repository) { it.copy(halt = why) }
        return if (why is Halt.Passing) Ran.AGAIN else Ran.ENDED
    }

    private fun troubled(repository: Long, trouble: GitHubTrouble): Ran {
        Log.w(TAG, "a backup was not made", trouble)
        val why = when (trouble) {
            // The connection says so itself.
            is GitHubTrouble.Ended, is GitHubTrouble.NotKept -> {
                change(repository) { it.copy(halt = null) }
                return Ran.ENDED
            }
            is GitHubTrouble.Unreached -> Halt.Passing.UNREACHED
            is GitHubTrouble.Offline, is GitHubTrouble.Slow -> Halt.Passing.CUT_OFF
            is GitHubTrouble.NotTrusted -> Halt.Passing.NOT_TRUSTED
            is GitHubTrouble.Limited -> {
                val now = clock.millis()
                change(repository) { it.copy(quiet = BackupNotes.Quiet(now, now + trouble.seconds * 1000)) }
                Halt.Passing.LIMITED
            }
            is GitHubTrouble.Down -> Halt.Passing.DOWN
            is GitHubTrouble.Strange, is GitHubTrouble.Missing, is GitHubTrouble.Invalid -> Halt.Passing.STRANGE
            is GitHubTrouble.Forbidden, is GitHubTrouble.AppRefused, is GitHubTrouble.EmailUnconfirmed -> Halt.Stopped.FORBIDDEN
        }
        return halted(repository, why)
    }

    /** Whether the last try is a day old, or there was none. */
    fun isDue(): Boolean {
        val chosen = connection.now().backsUpTo ?: return false
        val tried = notes(chosen).triedAt ?: return true
        return Math.abs(clock.millis() - tried) >= A_DAY.toMillis()
    }

    /**
     * Tells the user that there was no backup for [LATE], once until there is one. A connection that has to be made again counts too,
     * and none at all does not.
     */
    fun tellIfLate() {
        val chosen = connection.now().chosen ?: return
        val notes = notes(chosen)
        val now = clock.millis()
        // The user set the clock back.
        if (notes.countedFrom > now) return change(notes.repository) { it.copy(countedFrom = now) }
        if (now - notes.countedFrom < LATE.toMillis()) return
        val told = notes.told || notice.tell()
        change(notes.repository) { it.copy(late = true, told = told) }
    }

    companion object {
        private const val TAG = "Backups"
        val LATE: Duration = Duration.ofDays(7)

        /** A little less than a day, as the daily work does not come to the minute. */
        private val A_DAY: Duration = Duration.ofHours(22)
    }
}
