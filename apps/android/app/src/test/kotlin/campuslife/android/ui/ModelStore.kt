package campuslife.android.ui

import campuslife.android.data.CampusLifeDatabase
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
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

    /** A scope for a model, running on [dispatcher], with [context] added, as a handler that records what is not caught. */
    fun scope(dispatcher: CoroutineDispatcher = Dispatchers.Unconfined, context: CoroutineContext = EmptyCoroutineContext): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher + context).also { scopes += it }

    /** Makes each write the Outbox takes fail, as a full disk does, until [freeDisk]. */
    fun fillDisk() = db.openHelper.writableDatabase.execSQL("CREATE TRIGGER disk_full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END")

    fun freeDisk() = db.openHelper.writableDatabase.execSQL("DROP TRIGGER disk_full")

    override fun close() {
        runBlocking { for (scope in scopes) scope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }
}
