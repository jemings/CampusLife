package campuslife.android.ui

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher

/** Runs what is dispatched to it only when told, as a store busy on another thread; a model's flows may dispatch to it from theirs. */
class Held : CoroutineDispatcher() {
    private val blocks = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        blocks += block
    }

    fun runAll() {
        while (true) (blocks.poll() ?: return).run()
    }
}
