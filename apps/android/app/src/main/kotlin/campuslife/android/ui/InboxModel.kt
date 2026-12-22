package campuslife.android.ui

import android.util.Log
import campuslife.android.data.Review
import campuslife.wire.AcceptForm
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.ItemKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the user does on the Inbox: decisions, which [Review] queues or not, and what is typed on the way to one. */
interface InboxActions {
    /** Accepts, with the changes made to it. */
    fun accept(suggestionId: String)

    fun dismiss(suggestionId: String)

    /** Makes the Item typed of the Capture. */
    fun makeItem(captureId: String)

    /** Opens the editor of the Suggestion, called [name], as it was left. */
    fun edit(suggestionId: String, name: String)

    /** Changes what is typed in the editor open. */
    fun change(to: (InboxModel.Edit) -> InboxModel.Edit)

    /** Closes the editor and ends what was typed in it, as the back key does (#15 decision 19). */
    fun close()

    /** Offers the decisions of a card the Hub refused once more. */
    fun decideAgain(suggestionId: String)

    /** Changes the Item being made of the Capture. */
    fun type(captureId: String, to: (InboxModel.Make) -> InboxModel.Make)

    /** Ends what is told of a Suggestion or a Capture: that its last decision failed. */
    fun dismissFailed(id: String)

    /** Ends what is typed on a Suggestion or a Capture that takes no decision any more. */
    fun forget(id: String)
}

/**
 * The Inbox tab (#64): the Inbox as [Review] shows it, and the decisions taken on it, queued in [scope], off the main
 * thread. A card or Capture pressed is [pressed] until the Inbox shows a Mutation on it the Outbox took after the
 * press, whatever its state, or until the press queued none. What is on its way to a decision is [begun], here and not on
 * the screen, so a card pressed beside it, a fold or another tab leaves it as it was (#15 decision 9).
 */
class InboxModel(private val review: Review, private val scope: CoroutineScope) : InboxActions {
    /** An accept being edited: the card's [name], the cells changed, and whether a category is being typed, null until chosen. */
    data class Edit(val name: String, val changes: Map<Cell, CellValue> = emptyMap(), val ownCategory: Boolean? = null)

    /** An Item being made of a Capture; [kind] is one of [Review.MADE_KINDS]. */
    data class Make(val title: String = "", val kind: String? = null)

    /** What a press asks for. */
    enum class Press { ACCEPT, DISMISS, MAKE }

    /** What the user began on the Inbox and the Outbox has not taken, by the id of its Suggestion or Capture. */
    data class Begun(
        /** The Suggestion in the editor. */
        val open: String? = null,
        /** The edit [open], and each another card's was opened over. */
        val edits: Map<String, Edit> = emptyMap(),
        val makes: Map<String, Make> = emptyMap(),
        /** The refused cards that offer their decisions again. */
        val again: Set<String> = emptySet(),
        /** Pressed, and the Outbox has not answered: they take no typing. Each with the [Review.Shown.seqOf] it was pressed at. */
        val storing: Map<String, Long> = emptyMap(),
        /** The last press on each that the store failed, as on a full disk, or that the Outbox did not take as edited. */
        val failed: Map<String, Press> = emptyMap(),
        /** What the process before this one was [storing] as it was saved: the Inbox, once read, tells which were stored. */
        val asked: Map<String, Long> = emptyMap(),
    )

    private val pressedNow = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val beginning = MutableStateFlow(Begun())

    val begun: StateFlow<Begun> = beginning.asStateFlow()

    /** The Inbox, null until it is first read; followed only while a screen or the tab's badge shows it. */
    val shown: StateFlow<Review.Shown?> = review.observe()
        .onEach { now ->
            pressedNow.update { pressed -> pressed.filter { (id, at) -> now.seqOf(id) <= at } }
            beginning.update { it.over(now) }
        }
        .stateIn<Review.Shown?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** How many of the Inbox wait on the user: the tab's badge (decision 11). */
    val awaiting: StateFlow<Int> =
        shown.map { now -> now?.let { awaitingIn(it) } ?: 0 }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), 0)

    /**
     * The Suggestions and Captures pressed, each with the [Review.Shown.seqOf] the Inbox showed when it was pressed;
     * they take no other press.
     */
    val pressed: StateFlow<Map<String, Long>> = pressedNow.asStateFlow()

    override fun accept(suggestionId: String) = press(suggestionId, Press.ACCEPT) { held ->
        try {
            review.accept(suggestionId, held.edits[suggestionId]?.changes.orEmpty())
        } catch (refused: IllegalArgumentException) {
            Log.w(TAG, "the form refuses an accept of $suggestionId as the cache now has it", refused)
            false
        }
    }

    override fun dismiss(suggestionId: String) = press(suggestionId, Press.DISMISS) { review.dismiss(suggestionId) }

    override fun makeItem(captureId: String) = press(captureId, Press.MAKE) { held ->
        val make = held.makes[captureId]
        val kind = make?.kind
        kind != null && make.title.isNotBlank() && review.makeItem(captureId, make.title.trim(), ItemKind(kind)) != null
    }

    override fun edit(suggestionId: String, name: String) = beginning.update { now ->
        now.copy(
            open = suggestionId,
            // One opened and left as proposed has nothing to come back to.
            edits = mapOf(suggestionId to Edit(name)) + now.edits.filter { (id, edit) -> edit.changes.isNotEmpty() || id in now.storing },
        )
    }

    override fun change(to: (Edit) -> Edit) = beginning.update { now ->
        val id = now.open ?: return@update now
        val edit = now.edits[id]
        if (edit == null || id in now.storing) now else now.copy(edits = now.edits + (id to to(edit)))
    }

    /**
     * An edit being stored is not ended, as it goes back to the card if the Outbox does not take it; nor what was changed on
     * a card that is not here again yet, which the user cannot go on with.
     */
    override fun close() = beginning.update { now ->
        val id = now.open
        val stays = id == null || id in now.storing ||
            (shown.value?.awaits(id) == true && !now.edits[id]?.changes.isNullOrEmpty())
        if (stays) now.copy(open = null) else now.copy(open = null, edits = now.edits - id, failed = now.failed - id)
    }

    override fun decideAgain(suggestionId: String) = beginning.update { it.copy(again = it.again + suggestionId) }

    override fun type(captureId: String, to: (Make) -> Make) = beginning.update { now ->
        if (captureId in now.storing) return@update now
        val made = to(now.makes[captureId] ?: Make())
        now.copy(makes = if (made == Make()) now.makes - captureId else now.makes + (captureId to made))
    }

    override fun dismissFailed(id: String) = beginning.update { it.copy(failed = it.failed - id) }

    override fun forget(id: String) = beginning.update { it.without(id) }

    /**
     * Takes up what a process the system killed had begun, as the screen saved it. Only a process that begins is given one:
     * what a process that goes on once saved may have been stored since.
     */
    fun restore(saved: Begun) {
        beginning.value = shown.value?.let { saved.over(it) } ?: saved
    }

    /** Has the store [decide] on what is held as it is pressed, which the screen may not have drawn yet. */
    private fun press(id: String, what: Press, decide: (held: Begun) -> Boolean) {
        val at = shown.value?.seqOf(id) ?: 0L
        pressedNow.update { it + (id to at) }
        val held = beginning.getAndUpdate { it.copy(storing = it.storing + (id to at), failed = it.failed - id) }
        scope.launch {
            var taken = false
            val stored = written { taken = decide(held) } == Written.STORED
            if (!taken) pressedNow.update { it - id }
            beginning.update { now ->
                val after = now.copy(storing = now.storing - id)
                when {
                    taken -> after.without(id)
                    !stored || (what == Press.ACCEPT && id in now.edits) -> after.copy(failed = now.failed + (id to what))
                    else -> after
                }
            }
        }
    }

    private fun Begun.without(id: String) =
        copy(open = open.takeIf { it != id }, edits = edits - id, makes = makes - id, again = again - id, failed = failed - id, asked = asked - id)

    /**
     * What is still begun over the Inbox [now] shows. What was asked of the store before the process went ends, untold,
     * once its card is seen decided and the Outbox holds a Mutation of it queued since the press; else it was not stored,
     * and is as it was typed, to go on with or to be told of. For a Capture the Outbox shows only what the Hub has not
     * answered, so one no longer unclassified ends it. A cell the card does not have, as one another build saved, is left
     * out.
     */
    private fun Begun.over(now: Review.Shown): Begun {
        val kept = copy(edits = edits.mapValues { (id, edit) -> edit.within(now.card(id)?.form) })
        return asked.entries.fold(kept) { begun, (id, at) ->
            when {
                now.awaits(id) -> begun
                now.takesDecision(id) || !now.holds(id) -> begun.copy(asked = begun.asked - id)
                now.card(id) != null && now.seqOf(id) == 0L -> begun.copy(asked = begun.asked - id)
                else -> begun.without(id)
            }
        }
    }

    private fun Edit.within(form: AcceptForm?): Edit =
        if (form == null || form.cells.containsAll(changes.keys)) this else copy(changes = changes.filterKeys { it in form.cells })

    companion object {
        private const val TAG = "InboxModel"
        private const val STOP_AFTER_MS = 5_000L

        /** Of [shown], the cards that take a decision now (open, or refused) and the unclassified Captures. */
        fun awaitingIn(shown: Review.Shown): Int = shown.cards.count { it.decision.takesDecision() } + shown.captures.size
    }
}

/** Whether the Suggestion [id] takes an accept now, or the Capture [id] an Item made of it. */
internal fun Review.Shown.takesDecision(id: String): Boolean =
    card(id)?.let { it.form != null && it.decision.takesDecision() } ?: captures.any { it.id == id }

/** Whether a card takes a decision now: open, or refused and made again as a new Mutation (#64 decision 8). */
internal fun Review.Decision.takesDecision(): Boolean = this == Review.Decision.Open || this is Review.Decision.Refused
