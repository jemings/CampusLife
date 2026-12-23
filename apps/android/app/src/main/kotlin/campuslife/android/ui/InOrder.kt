package campuslife.android.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The local writes of one model, run in [scope] one at a time and in the order pressed (#239 decision 2): what an edit goes
 * over is worked out from those stored before it, and the choice made last is stored last. One that waits here is in memory
 * only, and ends with the process.
 */
class InOrder(private val scope: CoroutineScope) {
    private val waiting = Channel<() -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch { for (write in waiting) write() }
    }

    fun add(write: () -> Unit) {
        if (campuslife.android.data.Mutants.on("a-launch-for-each")) scope.launch { write() } else waiting.trySend(write)
    }
}
