package campuslife.android.data

import android.util.Log

/**
 * Runs [next], what follows a write once it is committed, such as asking for a sync pass. What is stored is reported
 * stored whatever becomes of [next]: a failure is logged, and the next write or the next pass sends this one too.
 */
internal fun afterCommit(next: () -> Unit) {
    try {
        next()
    } catch (failure: Exception) {
        Log.w("AfterCommit", "a write is stored, and what follows it failed", failure)
    }
}
