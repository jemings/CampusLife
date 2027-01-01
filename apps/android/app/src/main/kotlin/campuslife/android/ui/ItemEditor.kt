package campuslife.android.ui

import android.os.Bundle
import campuslife.android.agenda.AgendaList
import campuslife.android.agenda.ItemEdits
import campuslife.android.data.EntityRef
import campuslife.android.data.UserData
import campuslife.wire.DateValue
import campuslife.wire.MutableEntity
import campuslife.wire.Progress
import campuslife.wire.wireJson
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * The Item screen's edits (#117 decisions 6, 9): progress, the reminders and the due time, and the drafts the screen
 * types into, which live here as the edit state of the tab (#15 draws the same screen in a pane). Each write says what the
 * screen drew from [UserData.ItemView], the reminders as the array is held, in its own order, never as sorted for the screen
 * (decision 9); what it goes over is worked out as it is stored, one after the other in the order pressed ([writes], #239).
 * An edit the owner would refuse is not stored ([ItemEdits.checked]) and says why in [refusal]; one the store fails leaves the
 * value as drawn and says so in [failed] (#205).
 */
class ItemEditor(
    private val data: UserData,
    private val writes: InOrder,
    /** Told of the Item whose progress is set. */
    private val onProgress: (itemId: String) -> Unit = {},
) {
    /** The due time being typed for [itemId], on Seoul's clock, and whether its reminders move with it. */
    data class DueDraft(
        val itemId: String,
        val date: String,
        val time: String,
        val moveReminders: Boolean,
        /** What the typing started from, as drawn: the save goes over it (D18). */
        val drawn: Drawn,
        /**
         * Its save is being stored: until that write ends the draft takes no typing and no second save (#205).
         */
        val saving: Boolean = false,
    ) {
        /** Whether the user typed or chose anything on it. */
        internal val isTyped: Boolean get() = !moveReminders || (date to time) != ItemEdits.dueText(drawn.due)
    }

    /**
     * The due time and reminders [startDue] drew: the `due_at` and `fields.reminders` JSON as cached, the shape and value
     * they read as, and the [mark] of what they were drawn from. A value written elsewhere while the user typed is not
     * taken in: the save goes over what was drawn, and the owner answers it with a conflict.
     */
    data class Drawn(
        val dueJson: JsonElement,
        val due: DateValue?,
        val allDay: Boolean,
        val remindersJson: JsonElement,
        val mark: UserData.Mark = UserData.Mark(),
    ) {
        private val fields = JsonObject(mapOf("reminders" to remindersJson))
        val held: List<Instant>? get() = ItemEdits.held(fields)
        val readable: List<Instant> get() = ItemEdits.readable(fields)
    }

    /** A reminder being typed for [itemId], on Seoul's clock. */
    data class ReminderDraft(val itemId: String, val date: String, val time: String)

    /** Why the last edit of [itemId] was not queued. */
    data class Refused(val itemId: String, val why: ItemEdits.Refusal)

    private val dueDraft = MutableStateFlow<DueDraft?>(null)
    private val reminderDraft = MutableStateFlow<ReminderDraft?>(null)
    private val refused = MutableStateFlow<Refused?>(null)

    val due: StateFlow<DueDraft?> = dueDraft.asStateFlow()
    val reminder: StateFlow<ReminderDraft?> = reminderDraft.asStateFlow()
    val refusal: StateFlow<Refused?> = refused.asStateFlow()

    private val failing = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The Items whose last write the store failed, as on a full disk, a check of the list's among them, each until its next
     * write or [dismissFailed]: neither another Item opened nor the tab left ends it, as either may come before the store
     * has failed.
     */
    val failed: StateFlow<Set<String>> = failing.asStateFlow()

    /** Sets the progress of [view] to [to], none for null, over the progress the screen showed. */
    fun setProgress(view: UserData.ItemView, to: Progress?) {
        onProgress(view.id)
        val value = to?.let { wireJson.encodeToJsonElement(Progress.serializer(), it) } ?: JsonNull
        write(view.id, drawn(view, ItemEdits.PROGRESS)) { mapOf(ItemEdits.PROGRESS to value) }
    }

    fun typeReminder(itemId: String, date: String, time: String) {
        reminderDraft.value = ReminderDraft(itemId, date, time)
        refused.value = null
    }

    /**
     * Whether the due time of [itemId] is being typed. Its reminders are then not edited: the form shows where the save
     * moves them ([ItemEdits.Refusal.DUE_OPEN]).
     */
    fun typingDue(itemId: String): Boolean = dueDraft.value?.itemId == itemId

    /** Adds the reminder typed for [view] after its own. */
    fun addReminder(view: UserData.ItemView) {
        if (typingDue(view.id)) return refuse(view.id, ItemEdits.Refusal.DUE_OPEN)
        val draft = reminderDraft.value?.takeIf { it.itemId == view.id } ?: return refuse(view.id, ItemEdits.Refusal.NOT_A_TIME)
        val at = ItemEdits.typedInstant(draft.date, draft.time) ?: return refuse(view.id, ItemEdits.noTime(draft.date, draft.time))
        writeReminders(view, stored = { reminderDraft.compareAndSet(draft, null) }) { held -> ItemEdits.added(held, at) }
    }

    fun removeReminder(view: UserData.ItemView, at: Instant) {
        if (typingDue(view.id)) return refuse(view.id, ItemEdits.Refusal.DUE_OPEN)
        writeReminders(view) { held -> if (at in held) ItemEdits.removed(held, at) else null }
    }

    /** Starts typing a new due time for [view], from the one it shows, its reminders moving with it. */
    fun startDue(view: UserData.ItemView) {
        dueDraft.value = dueOf(view)
        refused.value = null
    }

    private fun dueOf(view: UserData.ItemView): DueDraft {
        val item = AgendaList.itemOf(view)
        val dueJson = ItemEdits.valueOf(view.row, ItemEdits.DUE)
        val remindersJson = ItemEdits.valueOf(view.row, ItemEdits.REMINDERS)
        val drawn = Drawn(dueJson, ItemEdits.dateValue(dueJson) ?: item?.dueAt, item?.allDay == true, remindersJson, view.mark)
        val (date, time) = ItemEdits.dueText(drawn.due)
        return DueDraft(view.id, date, time, moveReminders = true, drawn = drawn)
    }

    fun typeDue(date: String, time: String) = editingDue { it.copy(date = date, time = time) }

    fun moveRemindersWithDue(move: Boolean) = editingDue { it.copy(moveReminders = move) }

    /** Changes the due time typed, unless its save is being stored. */
    private fun editingDue(change: (DueDraft) -> DueDraft) {
        dueDraft.update { draft -> if (draft == null || draft.saving) draft else change(draft) }
    }

    fun cancelDue() {
        dueDraft.value = null
    }

    /** What saving the due time typed for [view] does ([ItemEdits.dueChange]); null while none is typed for it. */
    fun plan(view: UserData.ItemView): ItemEdits.DueChange? {
        val draft = dueDraft.value?.takeIf { it.itemId == view.id } ?: return null
        return draft.over(draft.drawn)
    }

    /** What this draft makes of the due time and the reminders [now] holds. */
    private fun DueDraft.over(now: Drawn): ItemEdits.DueChange =
        ItemEdits.dueChange(now.due, now.allDay, now.held, now.readable, date, time, moveReminders, began = drawn.due)

    /**
     * Saves the due time typed for [view] in one patch with the reminders it moves, as the Hub's Item form does, over
     * what [startDue] drew. What the fields say is what is saved: it is compared with the due time the save goes over as it is
     * stored, which this device may have set since, and not with the one drawn; as it is there, nothing is written. The
     * reminders that move are those the save goes over too.
     */
    fun saveDue(view: UserData.ItemView) {
        if (dueDraft.value?.saving == true) return
        when (val change = plan(view)) {
            null -> return refuse(view.id, ItemEdits.Refusal.NOT_A_TIME)
            ItemEdits.DueChange.Unchanged -> Unit
            is ItemEdits.DueChange.Refused -> return refuse(view.id, change.why)
            is ItemEdits.DueChange.Saves -> refusalOf(change.move)?.let { return refuse(view.id, it) }
        }
        val draft = dueDraft.value ?: return
        val saving = draft.copy(saving = true)
        dueDraft.value = saving
        val drawn = draft.drawn
        var why: ItemEdits.Refusal? = null
        val seen = UserData.Drawn(mapOf(ItemEdits.DUE to drawn.dueJson, ItemEdits.REMINDERS to drawn.remindersJson), drawn.mark)
        write(view.id, seen, ended = { outcome ->
            dueDraft.compareAndSet(saving, if (outcome == Written.STORED && why == null) null else draft)
            why?.let { refuse(view.id, it) }
        }) { standing ->
            val dueJson = standing.getValue(ItemEdits.DUE)
            val now = drawn.copy(
                dueJson = dueJson,
                due = if (dueJson == drawn.dueJson) drawn.due else ItemEdits.dateValue(dueJson),
                remindersJson = standing.getValue(ItemEdits.REMINDERS),
            )
            when (val change = draft.over(now)) {
                // Typed as it is there: the value itself, to its seconds, for the store to tell whether it is still shown.
                ItemEdits.DueChange.Unchanged -> mapOf(ItemEdits.DUE to dueJson)
                is ItemEdits.DueChange.Refused -> null.also { why = change.why }
                is ItemEdits.DueChange.Saves -> {
                    why = refusalOf(change.move)
                    if (why == null) writtenOf(change.move) else null
                }
            }
        }
    }

    private fun refusalOf(move: ItemEdits.DueMove): ItemEdits.Refusal? =
        (move.reminders?.let(ItemEdits::checked) as? ItemEdits.Checked.Refused)?.why

    private fun writtenOf(move: ItemEdits.DueMove): Map<String, JsonElement> {
        val moved = (move.reminders?.let(ItemEdits::checked) as? ItemEdits.Checked.Ok)?.reminders
        return mapOf(ItemEdits.DUE to ItemEdits.json(move.to)) + listOfNotNull(moved?.let { ItemEdits.REMINDERS to ItemEdits.json(it) })
    }

    /**
     * Queues what [edit] makes of the reminders of [view] that are there as it is stored, and runs [stored] once it is, or
     * says why the edit was refused; reminders that do not read, or an [edit] that gives null, queue nothing.
     */
    private fun writeReminders(view: UserData.ItemView, stored: () -> Unit = {}, edit: (List<Instant>) -> ItemEdits.Checked?) {
        var made: ItemEdits.Checked? = null
        write(view.id, drawn(view, ItemEdits.REMINDERS), ended = { outcome ->
            when (val checked = made) {
                null -> Unit
                is ItemEdits.Checked.Refused -> refuse(view.id, checked.why)
                is ItemEdits.Checked.Ok -> {
                    refused.value = null
                    if (outcome == Written.STORED) stored()
                }
            }
        }) { standing ->
            made = ItemEdits.held(JsonObject(mapOf("reminders" to standing.getValue(ItemEdits.REMINDERS))))?.let(edit)
            (made as? ItemEdits.Checked.Ok)?.let { mapOf(ItemEdits.REMINDERS to ItemEdits.json(it.reminders)) }
        }
    }

    /**
     * The Item screen is closed, another Item opened or the tab left: a due time nothing was typed on closes, and what was typed
     * is there as its Item is open again, unless one was typed for another Item since.
     */
    fun leave() {
        dueDraft.update { draft -> draft?.takeIf { it.isTyped } }
        refused.value = null
    }

    /** Ends what is typed for an Item that is not [here] any more: it was deleted for good. */
    fun forget(here: (itemId: String) -> Boolean) {
        dueDraft.update { draft -> draft?.takeIf { here(it.itemId) } }
        reminderDraft.update { draft -> draft?.takeIf { here(it.itemId) } }
    }

    /** What is typed and not stored, for a process the system kills to leave behind ([restore]); null for nothing. */
    fun saved(): Bundle? {
        val due = dueDraft.value?.takeIf { it.isTyped && !it.saving }?.run {
            Bundle().apply {
                putStringArray(DUE, arrayOf(itemId, date, time))
                putBoolean(MOVE, moveReminders)
            }
        }
        val reminder = reminderDraft.value?.run { Bundle().apply { putStringArray(REMINDER, arrayOf(itemId, date, time)) } }
        return listOfNotNull(due, reminder).kept(FIELD_CHARS).takeUnless { it.isEmpty() }?.let { each -> Bundle().apply { each.forEach(::putAll) } }
    }

    /** Takes up what [saved] gave, over the due time as the Item has it now; over an Item that is gone since, nothing. */
    fun restore(saved: Bundle) = writes.add {
        fun typed(key: String) = saved.getStringArray(key)?.takeIf { it.size == 3 && data.itemOrTrashed(it[0]) != null }
        typed(REMINDER)?.let { (id, date, time) -> reminderDraft.compareAndSet(null, ReminderDraft(id, date, time)) }
        typed(DUE)?.let { (id, date, time) ->
            val begun = data.itemOrTrashed(id)?.let(::dueOf) ?: return@let
            dueDraft.compareAndSet(null, begun.copy(date = date, time = time, moveReminders = saved.getBoolean(MOVE)))
        }
    }

    fun dismissFailed(itemId: String) = failing.update { it - itemId }

    /** Tells of a write of [itemId] the store failed, this editor's or a check of the list's. */
    fun tellFailed(itemId: String) = failing.update { it + itemId }

    private fun drawn(view: UserData.ItemView, key: String) = UserData.Drawn(mapOf(key to ItemEdits.valueOf(view.row, key)), view.mark)

    private fun refuse(itemId: String, why: ItemEdits.Refusal) {
        refused.value = Refused(itemId, why)
    }

    /**
     * Queues what [changes] makes of the values the edit goes over, begun on [drawn], and tells [ended] how the write ended,
     * which ends what was typed for it once it is stored: a write the store failed keeps it for the next press (#205).
     */
    private fun write(
        itemId: String,
        drawn: UserData.Drawn,
        ended: (Written) -> Unit = {},
        changes: (Map<String, JsonElement>) -> Map<String, JsonElement>?,
    ) {
        dismissFailed(itemId)
        writes.add {
            val outcome = written { data.patch(EntityRef(MutableEntity.ITEM, itemId), drawn, changes) }
            if (outcome.failed) tellFailed(itemId)
            ended(outcome)
        }
    }

    private companion object {
        const val DUE = "due"
        const val MOVE = "move"
        const val REMINDER = "reminder"
    }
}
