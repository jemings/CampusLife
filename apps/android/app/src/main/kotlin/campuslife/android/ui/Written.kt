package campuslife.android.ui

import kotlin.coroutines.cancellation.CancellationException

/** How a local write of user data ended (#205). */
internal enum class Written { STORED, GONE, FAILED }

/**
 * Runs [write]: an Item gone from this device meanwhile, as to the trash on another, is [Written.GONE], and any other
 * fault of the store [Written.FAILED].
 */
internal inline fun written(write: () -> Unit): Written = try {
    write()
    Written.STORED
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IllegalArgumentException) {
    Written.GONE
} catch (_: Exception) {
    Written.FAILED
}
