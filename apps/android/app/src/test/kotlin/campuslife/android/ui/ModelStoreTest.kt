package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.Review
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ModelStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** #151: InboxScreenTest closed the store while the Inbox's query ran on it, and the query failed the test. */
    @Test
    fun `the Inbox's query running as the store closes ends before the store closes, so the next runTest starts clean`() {
        // kotlinx-coroutines-test keeps the uncaught coroutine exceptions for the next runTest once a JVM ran one.
        runTest {}
        val holding = AtomicBoolean(true)
        val running = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java)
            .setQueryCallback(
                { sql, _ ->
                    // Room calls back in the query's own thread, before the query reads the store.
                    if ("web_snapshot" in sql && "FROM mutation_outbox" in sql && holding.compareAndSet(true, false)) {
                        running.countDown()
                        closed.await(1, TimeUnit.SECONDS)
                    }
                },
                Runnable::run,
            )
            .build()
        val store = ModelStore(db)
        val scope = store.scope(Dispatchers.IO)
        val model = InboxModel(Review(db, ZoneId.of("Asia/Seoul")), scope)
        scope.launch { model.shown.collect {} }
        assertTrue("the Inbox's query did not start", running.await(5, TimeUnit.SECONDS))

        store.close()
        closed.countDown()
        runBlocking { scope.coroutineContext.job.join() }

        assertNothingLeaked()
    }

    /** Fails with what a coroutine threw past its scope since the last runTest, which kotlinx-coroutines-test keeps for the next one. */
    private fun assertNothingLeaked() {
        try {
            runTest {}
        } catch (leaked: IllegalStateException) {
            throw AssertionError("a coroutine failed after the test was done: ${leaked.suppressed.toList()}", leaked.suppressed.firstOrNull() ?: leaked)
        }
    }
}
