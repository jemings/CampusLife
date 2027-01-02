package campuslife.android.backup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import campuslife.android.data.OwnerMoments
import campuslife.android.github.GitHubConnection
import campuslife.android.github.chosen
import java.time.Clock
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** One backup in the background. WorkManager ends a run after ten minutes or as the network goes, and begins the next, which goes on from there. */
class BackupWorker(context: Context, params: WorkerParameters, private val backups: Backups) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = when (backups.run()) {
        Backups.Ran.ENDED -> Result.success()
        Backups.Ran.AGAIN -> Result.retry()
    }
}

/** Makes [BackupWorker]s for WorkManager; every other worker class is left to other factories. */
class BackupWorkerFactory(private val backups: () -> Backups?) : WorkerFactory() {
    override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
        if (workerClassName == BackupWorker::class.java.name) backups()?.let { BackupWorker(appContext, workerParameters, it) } else null
}

/**
 * When a backup is made (#312 decision 14): [QUIET] after the last change and no later than [LONGEST] after the first, once a day, and
 * at once as the user presses or the rows were restored. All of these are the one unique work [NAME], so there are never two.
 */
class BackupWaking(
    private val work: () -> WorkManager,
    private val connection: GitHubConnection,
    private val moments: OwnerMoments,
    private val backups: Backups,
    private val clock: Clock,
) {
    /** The change_seq a backup was last asked for, by this process. */
    private var asked: Long? = null

    /** There was no repository to back up to when last looked. */
    private var wasApart = false

    /** Whether the user pressed, and the backup has not begun: there is no network, or another app's work goes first. */
    val isAwaited: Flow<Boolean> get() = works().map { all -> all.any { it.isAwaited } }

    /** Once it was tried it is a retry like any other. */
    private val WorkInfo.isAwaited: Boolean get() = state == WorkInfo.State.ENQUEUED && PRESSED in tags && runAttemptCount == 0

    /** Follows the changes for as long as the process lives. */
    suspend fun follow() {
        // Reads the connection, which tells nobody anything before.
        connection.now()
        combine(connection.state, moments.observeChangeSeq(), works()) { _, seq, _ -> follow(seq) }.collect { }
    }

    private fun follow(seq: Long?) {
        val chosen = connection.now().backsUpTo
        // As it is now: what the flow brought may be from before the last one was asked for.
        val open = works(work()).filterNot { it.state.isFinished }
        if (chosen == null) {
            wasApart = true
            if (connection.now().chosen == null) backups.forget()
            if (open.isNotEmpty()) work().cancelUniqueWork(NAME)
            return
        }
        if (wasApart) backups.beginAnew(chosen)
        wasApart = false
        val notes = backups.notes(chosen)
        // What a run that goes on does not take along is asked for as it ends, which comes here too.
        if (seq == null || seq == notes.triedSeq || open.any { it.state == WorkInfo.State.RUNNING || it.isAwaited }) return
        // Of a retry another process cannot tell whether it was asked for before the change or for it.
        val isAsked = open.isNotEmpty() && notes.waitsSince != null && (asked == seq || asked == null && open.all { it.runAttemptCount == 0 })
        asked = seq
        if (isAsked) return
        val left = Duration.ofMillis(backups.waitsSince(chosen) - clock.millis()) + LONGEST
        // Until the repository has this phone's own commit, the phone that made the last one goes on writing there.
        val wait = if (notes.over != null && notes.triedSeq == null) Duration.ZERO else minOf(left, QUIET).coerceAtLeast(Duration.ZERO)
        ask(ExistingWorkPolicy.REPLACE) { setInitialDelay(wait.toMillis(), TimeUnit.MILLISECONDS) }
    }

    /** "지금 백업". One under way goes on. */
    fun press() {
        if (works(work()).any { it.state == WorkInfo.State.RUNNING }) return
        ask(ExistingWorkPolicy.REPLACE) {
            setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            addTag(PRESSED)
        }
    }

    /** Has a backup looked for changes when none has for a day. */
    fun daily() {
        if (backups.isDue()) ask(ExistingWorkPolicy.KEEP) {}
    }

    private fun works(): Flow<List<WorkInfo>> = work().getWorkInfosForUniqueWorkFlow(NAME)

    private fun works(work: WorkManager): List<WorkInfo> = work.getWorkInfosForUniqueWork(NAME).get()

    private fun ask(policy: ExistingWorkPolicy, more: OneTimeWorkRequest.Builder.() -> Unit) {
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, QUIET.toMillis(), TimeUnit.MILLISECONDS)
            .apply(more)
            .build()
        work().enqueueUniqueWork(NAME, policy, request)
    }

    companion object {
        const val NAME = "backup"
        private const val PRESSED = "pressed"
        val QUIET: Duration = Duration.ofMinutes(10)
        val LONGEST: Duration = Duration.ofHours(1)
    }
}
