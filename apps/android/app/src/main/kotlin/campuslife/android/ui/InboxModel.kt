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
    fun accept(suggestionId: String, changes: Map<Cell, CellValue> = emptyMap())

    fun dismiss(suggestionId: String)

    fun makeItem(captureId: String, title: String, kind: ItemKind)
}

/**
 * The Inbox tab (#64): the Inbox as [Review] shows it, and the decisions taken on it, queued in [scope], off the main
 * thread. From a press until the Inbox shows a decision on the card or Capture pressed, or none was queued, it is
 * [pressed].
 */
class InboxModel(private val review: Review, private val scope: CoroutineScope) : InboxActions {
    private val pressedNow = MutableStateFlow<Set<String>>(emptySet())

    /** The Inbox, null until it is first read; followed only while a screen or the tab's badge shows it. */
    val shown: StateFlow<Review.Shown?> = review.observe()
        .onEach { now -> pressedNow.update { pressed -> pressed.filterTo(HashSet()) { awaits(now, it) } } }
        .stateIn<Review.Shown?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** How many of the Inbox wait on the user: the tab's badge (decision 11). */
    val awaiting: StateFlow<Int> =
        shown.map { now -> now?.let { awaitingIn(it) } ?: 0 }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), 0)

    /** The Suggestions and Captures pressed whose decision the Inbox does not show yet; they take no other press. */
    val pressed: StateFlow<Set<String>> = pressedNow.asStateFlow()

    private val notSentNow = MutableStateFlow<String?>(null)

    /** The Suggestion whose edited accept was last not queued, as when it was decided meanwhile; null from the next press. */
    val notSent: StateFlow<String?> = notSentNow.asStateFlow()

    override fun accept(suggestionId: String, changes: Map<Cell, CellValue>) = press(suggestionId, edited = changes.isNotEmpty()) {
        try {
            review.accept(suggestionId, changes)
        } catch (refused: IllegalArgumentException) {
            Log.w(TAG, "the form refuses an accept of $suggestionId as the cache now has it", refused)
            false
        }
    }

    override fun dismiss(suggestionId: String) = press(suggestionId, edited = false) { review.dismiss(suggestionId) }

    override fun makeItem(captureId: String, title: String, kind: ItemKind) =
        press(captureId, edited = false) { review.makeItem(captureId, title, kind) != null }

    private fun press(id: String, edited: Boolean, decide: () -> Boolean) {
        notSentNow.value = null
        pressedNow.update { it + id }
        scope.launch {
            if (!decide()) {
                pressedNow.update { it - id }
                if (edited) notSentNow.value = id
            }
        }
    }

    companion object {
        private const val TAG = "InboxModel"
        private const val STOP_AFTER_MS = 5_000L

        /** Of [shown], the cards that take a decision now (open, or refused) and the unclassified Captures. */
        fun awaitingIn(shown: Review.Shown): Int = shown.cards.count { it.takesDecision() } + shown.captures.size

        /** Whether [shown] still offers a decision on the Suggestion or Capture [id]: it does not show one taken yet. */
        private fun awaits(shown: Review.Shown, id: String): Boolean =
            shown.cards.any { it.suggestion.id == id && it.takesDecision() } || shown.captures.any { it.id == id }

        private fun Review.Card.takesDecision(): Boolean = decision == Review.Decision.Open || decision is Review.Decision.Refused
    }
}
