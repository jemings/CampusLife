package campuslife.android.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking

/** The scope a test gives a model. Closing it ends the model's work, a query it was running included. */
class ModelScope : CoroutineScope by CoroutineScope(Dispatchers.Unconfined), AutoCloseable {
    override fun close() {
        val work = coroutineContext.job
        runBlocking { work.cancelAndJoin() }
    }
}
