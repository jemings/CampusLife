package campuslife.android.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

/** The scope a test gives a model, closed before the store the model reads. */
class ModelScope : CoroutineScope by CoroutineScope(Dispatchers.Unconfined), AutoCloseable {
    override fun close() = cancel()
}
