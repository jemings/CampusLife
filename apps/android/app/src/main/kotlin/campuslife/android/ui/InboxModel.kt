package campuslife.android.ui

import android.util.Log
import campuslife.android.data.Review
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.ItemKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What pressing on the Inbox asks for: each a decision [Review] queues, or not when it takes none now. */
interface InboxActions {
    fun accept(suggestionId: String, changes: Map<Cell, CellValue> = emptyMap())

    fun dismiss(suggestionId: String)

    fun makeItem(captureId: String, title: String, kind: ItemKind)
}

/** The Inbox tab (#64): the Inbox as [Review] shows it, and the decisions taken on it, queued off the main thread. */
class InboxModel(private val review: Review, private val scope: CoroutineScope) : InboxActions {
    /** The Inbox, null until it is first read; followed only while a screen or the tab's badge shows it. */
    val shown: StateFlow<Review.Shown?> =
        review.observe().stateIn<Review.Shown?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** How many of the Inbox wait on the user: the tab's badge (decision 11). */
    val awaiting: StateFlow<Int> =
        shown.map { now -> now?.let { awaitingIn(it) } ?: 0 }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), 0)

    private val decidedHere = MutableStateFlow<List<String>>(emptyList())

    /**
     * The Suggestions decided on this screen since the app started, the last first: a card leaves the Inbox once its
     * decision is pulled, and these show how each ended (decision 3).
     */
    val decided: StateFlow<List<String>> = decidedHere.asStateFlow()

    override fun accept(suggestionId: String, changes: Map<Cell, CellValue>) {
        scope.launch {
            val queued = try {
                review.accept(suggestionId, changes)
            } catch (refused: IllegalArgumentException) {
                Log.w(TAG, "the form refuses an accept of $suggestionId as the cache now has it", refused)
                false
            }
            if (queued) decidedNow(suggestionId)
        }
    }

    override fun dismiss(suggestionId: String) {
        scope.launch { if (review.dismiss(suggestionId)) decidedNow(suggestionId) }
    }

    override fun makeItem(captureId: String, title: String, kind: ItemKind) {
        scope.launch { review.makeItem(captureId, title, kind) }
    }

    private fun decidedNow(suggestionId: String) = decidedHere.update { listOf(suggestionId) + (it - suggestionId) }

    companion object {
        private const val TAG = "InboxModel"
        private const val STOP_AFTER_MS = 5_000L

        /** Of [shown], the cards that take a decision now (open, or refused) and the unclassified Captures. */
        fun awaitingIn(shown: Review.Shown): Int =
            shown.cards.count { it.decision == Review.Decision.Open || it.decision is Review.Decision.Refused } + shown.captures.size
    }
}
