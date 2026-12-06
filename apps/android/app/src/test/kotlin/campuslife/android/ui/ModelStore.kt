package campuslife.android.ui

import campuslife.android.data.CampusLifeDatabase
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** The store a test's models read, and the scopes they run in. Closing it ends the scopes' work, then closes [db]. */
class ModelStore(val db: CampusLifeDatabase) : AutoCloseable {
    private val scopes = ConcurrentLinkedQueue<CoroutineScope>()

    /** A scope for a model, running on [dispatcher]. */
    fun scope(dispatcher: CoroutineDispatcher = Dispatchers.Unconfined): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    override fun close() {
        for (scope in scopes) scope.cancel()
        db.close()
    }
}
