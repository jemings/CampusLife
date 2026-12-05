package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.UserData
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ModelScopeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** #132: a query CampusModelTest's model ran as its scope closed failed on the closed store and failed the next runTest. */
    @Test
    fun `a query running as the scope closes ends before the store closes, so the next runTest starts clean`() {
        // kotlinx-coroutines-test keeps the uncaught coroutine exceptions for the next runTest once a JVM ran one.
        runTest {}
        val db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).build()
        val scope = ModelScope()
        val suspended = CountDownLatch(1)
        val running = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val query = scope.launch {
            // An unconfined coroutine goes on in the thread that resumed it, as the model's collector goes on in Room's.
            withContext(Dispatchers.IO) { suspended.await() }
            running.countDown()
            closed.await(1, TimeUnit.SECONDS)
            UserData(db).items()
        }
        suspended.countDown()
        running.await()

        scope.close()
        db.close()
        closed.countDown()
        runBlocking { query.join() }

        runTest {}
    }
}
