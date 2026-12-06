package campuslife.android.ui

import campuslife.android.data.CampusLifeDatabase
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking

/**
 * The store a test's models read, and the scopes they run in. Closing it ends the scopes' work, a query a collector was
 * running on Room's thread included, and only then closes [db] (#132, #151).
 */
class ModelStore(val db: CampusLifeDatabase) : AutoCloseable {
    private val scopes = ConcurrentLinkedQueue<CoroutineScope>()

    /** A scope for a model, running on [dispatcher]. */
    fun scope(dispatcher: CoroutineDispatcher = Dispatchers.Unconfined): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    override fun close() {
        runBlocking { for (scope in scopes) scope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }
}
