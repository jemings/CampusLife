package campuslife.android.ui

import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher

/** Runs what is dispatched to it only when told, as a store busy on another thread; a model's flows may dispatch to it from theirs. */
class Held : CoroutineDispatcher() {
    private val blocks = ConcurrentLinkedDeque<Runnable>()

    @Volatile
    private var released = false

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        blocks += block
        if (released) runAll()
    }

    /** Holds nothing from now on: work cancelled here ends only once it is run. */
    fun release() {
        released = true
        runAll()
    }

    fun runAll() {
        while (true) (blocks.poll() ?: return).run()
    }

    /** Runs the one given last before those given earlier, as threads may; false when there is none. */
    fun runLast(): Boolean {
        (blocks.pollLast() ?: return false).run()
        return true
    }
}
