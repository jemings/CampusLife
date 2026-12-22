package campuslife.android.ui

import android.database.SQLException
import android.util.Log
import kotlin.coroutines.cancellation.CancellationException

/** How a local write of user data ended (#205). */
internal enum class Written {
    STORED,

    /** Refused, as for an Item gone from this device meanwhile. */
    GONE,

    /** The store failed it, as on a full disk. */
    FAILED,

    /** A fault of the app: nothing was stored, and nothing the user mends would let it be. */
    BROKEN,
    ;

    /** Neither stored nor refused: what was typed is still to be stored. */
    val failed: Boolean get() = this == FAILED || this == BROKEN
}

/**
 * Runs [write]: an Item gone from this device meanwhile, as to the trash on another, is [Written.GONE], a failure of the
 * store [Written.FAILED], and any other fault [Written.BROKEN]. Each is logged, as no screen shows its cause.
 */
internal inline fun written(write: () -> Unit): Written = try {
    write()
    Written.STORED
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (refused: IllegalArgumentException) {
    unwritten(Written.GONE, refused)
} catch (store: SQLException) {
    unwritten(Written.FAILED, store)
} catch (fault: Exception) {
    unwritten(Written.FAILED, fault)
}

internal fun unwritten(how: Written, why: Exception): Written = how.also { Log.w("Written", "a write ended $it", why) }
