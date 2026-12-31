package campuslife.android

import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowProcess
import org.robolectric.util.ReflectionHelpers

/** What is done for the store once a day and after a start, with no network. */
@RunWith(AndroidJUnit4::class)
class UpkeepTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val done = mutableListOf<String>()

    private fun step(name: String, act: () -> Unit = {}) = name to { act().also { done += name } }

    @Test
    fun `a step that fails holds up no other, and the whole is said to be undone`() {
        val upkeep = Upkeep(listOf(step("하나"), step("둘") { error("the disk is full") }, step("셋")))

        assertFalse(upkeep.run())

        assertEquals(listOf("하나", "셋"), done)
        assertTrue(Upkeep(listOf(step("넷"))).run())
    }

    /** It is of the same application class, and may read none of its files. */
    @Test
    fun `the process a PDF is drawn in looks after nothing of the app's`() {
        awaitUpkeep()
        fun looksAfterIt(uid: Int): Boolean {
            val asked = AtomicBoolean()
            ReflectionHelpers.setField(app, "graph\$delegate", lazy { asked.set(true); AppGraph(app) })
            ShadowProcess.setUid(uid)
            app.onCreate()
            awaitUpkeep()
            return asked.get()
        }

        assertTrue(looksAfterIt(Process.FIRST_APPLICATION_UID))
        assertFalse(looksAfterIt(FIRST_ISOLATED_UID))
    }

    @Test
    fun `the worker does the upkeep, and is tried again when a step failed`() {
        var fails = true
        val upkeep = Upkeep(listOf(step("하나") { check(!fails) { "the disk is full" } }))
        fun run(): Result = runBlocking {
            TestListenableWorkerBuilder<UpkeepWorker>(app).setWorkerFactory(UpkeepWorkerFactory { upkeep }).build().doWork()
        }

        assertEquals(Result.retry(), run())
        fails = false
        assertEquals(Result.success(), run())
        assertEquals(listOf("하나"), done)
    }

    @Test
    fun `it is asked for once, every day, on any network and none`() {
        val upkeep = Upkeep(emptyList())
        val configuration = Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(UpkeepWorkerFactory { upkeep }).build()
        awaitUpkeep()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, configuration)
        val work = WorkManager.getInstance(app)

        UpkeepWorker.keepDaily(work)
        val first = work.getWorkInfosForUniqueWork("upkeep").get().single()
        UpkeepWorker.keepDaily(work)

        val asked = work.getWorkInfosForUniqueWork("upkeep").get().single()
        assertEquals("a second start asked anew", first.id, asked.id)
        // The run WorkManager began at the first asking may go on still, on its own thread.
        assertFalse("${asked.state}", asked.state.isFinished)
        assertEquals(TimeUnit.DAYS.toMillis(1), asked.periodicityInfo?.repeatIntervalMillis)
        assertEquals(NetworkType.NOT_REQUIRED, asked.constraints.requiredNetworkType)
    }

    @Test
    fun `the worker the system starts by itself is the app's own`() {
        awaitUpkeep()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, app.workManagerConfiguration)
        val worker = TestListenableWorkerBuilder<UpkeepWorker>(app).setWorkerFactory(app.workManagerConfiguration.workerFactory).build()

        assertEquals(Result.success(), runBlocking { worker.doWork() })
    }

    private companion object {
        /** Process.FIRST_ISOLATED_UID, which is hidden. */
        const val FIRST_ISOLATED_UID = 99_000
    }
}
