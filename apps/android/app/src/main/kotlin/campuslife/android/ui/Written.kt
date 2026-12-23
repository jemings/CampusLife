package campuslife.android.ui

import android.database.SQLException
import android.util.Log
import campuslife.android.data.NotHeld
import kotlin.coroutines.cancellation.CancellationException

/** How a local write of user data ended (#205). */
internal enum class Written {
    STORED,

    /** Refused, as for an Item gone to the trash meanwhile. */
    GONE,

    /** The Item is not on this device now, as while the rows are read again ([NotHeld]). */
    NOT_HELD,

    /** The store failed it, as on a full disk. */
    FAILED,

    /** A fault of the app: nothing was stored, and nothing the user mends would let it be. */
    BROKEN,
    ;

    /** Neither stored nor refused: what was typed is still to be stored. */
    val failed: Boolean get() = this == NOT_HELD && !campuslife.android.data.Mutants.on("not-held-is-not-told") || this == FAILED || this == BROKEN
}

/**
 * Runs [write]: an Item gone to the trash meanwhile, as on another device, is [Written.GONE], one this device does not hold
 * [Written.NOT_HELD], a failure of the store [Written.FAILED], and any other fault [Written.BROKEN]. Each is logged, as no
 * screen shows its cause.
 */
internal inline fun written(write: () -> Unit): Written = try {
    write()
    Written.STORED
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (absent: NotHeld) {
    unwritten(Written.NOT_HELD, absent)
} catch (refused: IllegalArgumentException) {
    unwritten(Written.GONE, refused)
} catch (store: SQLException) {
    unwritten(Written.FAILED, store)
} catch (fault: Exception) {
    unwritten(Written.BROKEN, fault)
}

internal fun unwritten(how: Written, why: Exception): Written = how.also { Log.w("Written", "a write ended $it", why) }
