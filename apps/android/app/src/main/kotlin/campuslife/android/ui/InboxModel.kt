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
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What pressing on the Inbox asks for: each a decision [Review] queues, or not when it takes none now. */
interface InboxActions {
    /** Accepts, edited by [changes]; [onQueued] is told, on any thread, whether the Outbox took the accept. */
    fun accept(suggestionId: String, changes: Map<Cell, CellValue> = emptyMap(), onQueued: (Boolean) -> Unit = {})

    fun dismiss(suggestionId: String)

    fun makeItem(captureId: String, title: String, kind: ItemKind)
}

/**
 * The Inbox tab (#64): the Inbox as [Review] shows it, and the decisions taken on it, queued in [scope], off the main
 * thread. A card or Capture pressed is [pressed] until the Inbox shows a Mutation on it the Outbox took after the
 * press, whatever its state, or until the press queued none.
 */
class InboxModel(private val review: Review, private val scope: CoroutineScope) : InboxActions {
    private val pressedNow = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** The Inbox, null until it is first read; followed only while a screen or the tab's badge shows it. */
    val shown: StateFlow<Review.Shown?> = review.observe()
        .onEach { now -> pressedNow.update { pressed -> pressed.filter { (id, at) -> now.seqOf(id) <= at } } }
        .stateIn<Review.Shown?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** How many of the Inbox wait on the user: the tab's badge (decision 11). */
    val awaiting: StateFlow<Int> =
        shown.map { now -> now?.let { awaitingIn(it) } ?: 0 }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), 0)

    /**
     * The Suggestions and Captures pressed, each with the [Review.Shown.seqOf] the Inbox showed when it was pressed;
     * they take no other press.
     */
    val pressed: StateFlow<Map<String, Long>> = pressedNow.asStateFlow()

    override fun accept(suggestionId: String, changes: Map<Cell, CellValue>, onQueued: (Boolean) -> Unit) = press(suggestionId, onQueued) {
        try {
            review.accept(suggestionId, changes)
        } catch (refused: IllegalArgumentException) {
            Log.w(TAG, "the form refuses an accept of $suggestionId as the cache now has it", refused)
            false
        }
    }

    override fun dismiss(suggestionId: String) = press(suggestionId) { review.dismiss(suggestionId) }

    override fun makeItem(captureId: String, title: String, kind: ItemKind) =
        press(captureId) { review.makeItem(captureId, title, kind) != null }

    private fun press(id: String, onQueued: (Boolean) -> Unit = {}, decide: () -> Boolean) {
        val at = shown.value?.seqOf(id) ?: 0L
        pressedNow.update { it + (id to at) }
        scope.launch {
            val queued = decide()
            if (!queued) pressedNow.update { it - id }
            onQueued(queued)
        }
    }

    companion object {
        private const val TAG = "InboxModel"
        private const val STOP_AFTER_MS = 5_000L

        /** Of [shown], the cards that take a decision now (open, or refused) and the unclassified Captures. */
        fun awaitingIn(shown: Review.Shown): Int =
            shown.cards.count { it.decision == Review.Decision.Open || it.decision is Review.Decision.Refused } + shown.captures.size
    }
}
