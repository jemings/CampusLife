package campuslife.android

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What the app does for its store as its process starts and once a day, with no screen and no network: the [steps], each of
 * which says in its name what it does. One that fails is told in the log and holds up no other; it is done again the next time.
 */
class Upkeep(private val steps: List<Pair<String, () -> Unit>>) {
    /** True when every step was done. One at a time, as a start and the daily work may come together. */
    @Synchronized
    fun run(): Boolean = steps.map { (name, step) ->
        try {
            step()
            true
        } catch (failure: Exception) {
            Log.w(TAG, "$name failed; it is tried again the next time", failure)
            false
        }
    }.all { it }

    private companion object {
        const val TAG = "Upkeep"
    }
}

/** The daily [Upkeep]. */
class UpkeepWorker(context: Context, params: WorkerParameters, private val upkeep: Upkeep) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = if (withContext(Dispatchers.IO) { upkeep.run() }) Result.success() else Result.retry()

    companion object {
        private const val DAILY = "upkeep"

        /** Has WorkManager run it every day from now on. It keeps what it was told before, so a start asks for no run of its own. */
        fun keepDaily(work: WorkManager) {
            val request = PeriodicWorkRequestBuilder<UpkeepWorker>(1, TimeUnit.DAYS).build()
            work.enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}

/** Makes [UpkeepWorker]s for WorkManager; every other worker class is left to the default factory. */
class UpkeepWorkerFactory(private val upkeep: () -> Upkeep) : WorkerFactory() {
    override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
        if (workerClassName == UpkeepWorker::class.java.name) UpkeepWorker(appContext, workerParameters, upkeep()) else null
}
