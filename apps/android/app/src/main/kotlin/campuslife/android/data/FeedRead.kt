package campuslife.android.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/**
 * How much of the Hub's feed the cache holds, as this process has seen it: a row missing from the cache is one the Hub
 * does not have only once the feed was read to its end.
 */
enum class FeedRead {
    /** No pull has ended in this process yet, and one before it may have been killed as it read the feed from its start. */
    UNKNOWN,

    /** The cache is filled from the feed's start, as after an epoch change (D24): what is missing may still come. */
    AGAIN,

    /** A pull has ended, and the cache was not emptied since. */
    WHOLE,
}

/**
 * Each of [rows], read from the cache, with how much of the feed it held then. [AGAIN][FeedRead.AGAIN] is set before the
 * cache is emptied and [WHOLE][FeedRead.WHOLE] after the last page is in it, so rows are WHOLE only when they were asked
 * for after the one and read before the other.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun <T, R> StateFlow<FeedRead>.over(rows: Flow<T>, of: (T, FeedRead) -> R): Flow<R> =
    flatMapLatest { asked -> rows.map { of(it, if (value == asked) asked else FeedRead.AGAIN) } }

/**
 * Whether the Hub purged what [held] tells the cache has: false while a row of it is here, true once the whole feed was
 * read and none is, and nothing while that is not known (D40).
 */
fun StateFlow<FeedRead>.purged(held: Flow<Boolean>): Flow<Boolean> = over(held) { here, read ->
    when {
        here -> false
        read == FeedRead.WHOLE -> true
        else -> null
    }
}.filterNotNull().distinctUntilChanged()
