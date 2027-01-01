package campuslife.android

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import java.time.Duration
import java.time.Instant
import org.robolectric.Shadows.shadowOf

/**
 * Waits for the [Upkeep] the start of the process under test began, and for the first run of the daily work it asks for,
 * which WorkManager begins at once, through the main thread. A test that makes a graph of its own beside the application's has
 * two over one folder, which the app never has: the look of the one takes the part of a copy the other is writing for
 * abandoned. One that has a WorkManager of its own shares it with the start, and a worker given to it while that asks for the
 * daily work runs later than the call returns.
 */
internal fun awaitUpkeep() {
    val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    app.starting.join(30_000)
    check(!app.starting.isAlive) { "the upkeep of the start did not end" }
    val work = WorkManager.getInstance(app)
    // The process has one, and that of an earlier test runs nothing over the folder of this application.
    if ((work as WorkManagerImpl).applicationContext !== app) return
    val until = Instant.now().plusSeconds(30)
    while (work.getWorkInfosForUniqueWork("upkeep").get().singleOrNull()?.isDoneForToday() != true) {
        check(Instant.now() < until) { "the first daily upkeep did not end" }
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(10)
    }
}

private fun WorkInfo.isDoneForToday(): Boolean =
    state == WorkInfo.State.ENQUEUED && Instant.ofEpochMilli(nextScheduleTimeMillis) > Instant.now() + Duration.ofHours(1)
