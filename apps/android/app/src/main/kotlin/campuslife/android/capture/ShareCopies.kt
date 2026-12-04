package campuslife.android.capture

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * The copies of what other apps share, run in the app's [scope] rather than a screen's (decision 14): a share the user
 * leaves while it copies is still kept, and [tell] says how it ended, as the screen that would have said so may be gone.
 */
class ShareCopies(private val scope: CoroutineScope, private val tell: (Int) -> Unit) {
    /** Starts [copy], which returns the message to tell the user; it is told once, whoever waits for the result. */
    fun start(copy: () -> Int): Deferred<Int> = scope.async { copy().also(tell) }
}
