package campuslife.android.ui

import campuslife.android.agenda.AgendaList
import campuslife.android.agenda.ItemEdits
import campuslife.android.data.EntityRef
import campuslife.android.data.UserData
import campuslife.wire.DateValue
import campuslife.wire.MutableEntity
import campuslife.wire.Progress
import campuslife.wire.wireJson
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * The Item screen's edits (#117 decisions 6, 9): progress, the reminders and the due time, and the drafts the screen
 * types into, which live here as the edit state of the tab (#15 draws the same screen in a pane). Each write takes as its
 * `seen` the value the screen drew from [UserData.ItemView]: progress and the due time as shown (D18), the reminders as
 * the array is held, in its own order, never as sorted for the screen (decision 9). An edit the Hub would refuse is not
 * queued ([ItemEdits.checked]) and says why in [refusal]; one the store fails leaves the value as drawn and says so in
 * [failed] (#205).
 */
class ItemEditor(
    private val data: UserData,
    private val scope: CoroutineScope,
    /** Told of the Item whose progress is set. */
    private val onProgress: (itemId: String) -> Unit = {},
) {
    /** The due time being typed for [itemId], on Seoul's clock, and whether its reminders move with it. */
    data class DueDraft(
        val itemId: String,
        val date: String,
        val time: String,
        val moveReminders: Boolean,
        /** What the typing started from, as drawn: the save compares with it and sends it as `seen` (D18). */
        val drawn: Drawn,
        /**
         * Its save is being stored: until that write ends the draft takes no typing and no second save, which would go
         * out over [drawn] and not over the first save (#205).
         */
        val saving: Boolean = false,
    )

    /**
     * The due time and reminders [startDue] drew: the `due_at` and `fields.reminders` JSON as cached, which go out as
     * `seen`, and the shape and value they read as. A value another device wrote while the user typed is not taken in:
     * the save goes out over what was drawn, and the Hub answers it with a conflict.
     */
    data class Drawn(val dueJson: JsonElement, val due: DateValue?, val allDay: Boolean, val remindersJson: JsonElement) {
        private val fields = JsonObject(mapOf("reminders" to remindersJson))
        val held: List<Instant>? get() = ItemEdits.held(fields)
        val readable: List<Instant> get() = ItemEdits.readable(fields)
    }

    /** A reminder being typed for [itemId], on Seoul's clock. */
    data class ReminderDraft(val itemId: String, val date: String, val time: String)

    /** Why the last edit of [itemId] was not queued. */
    data class Refused(val itemId: String, val why: ItemEdits.Refusal)

    /** This editor's last write of a key: what it went over, what it wrote, the drawing pressed, and whether it is stored. */
    private class Own(val over: JsonElement, val wrote: JsonElement, val pressedOn: UserData.ItemView) {
        @Volatile
        var stored = false
    }

    /**
     * This editor's last write of each (Item, key). A second edit pressed before the first is drawn goes over the first
     * (D18), not over the value both were pressed on: so it does when pressed on the same drawing, or while the first is
     * not yet stored and the screen still draws what it went over, as no drawing can hold it yet. Any other drawing is
     * what the screen shows, this device's write or another's or an answer that took it back, and the edit goes over it.
     * It is not a draft: it ends with the next drawing, not with the screen.
     */
    private val own = ConcurrentHashMap<Pair<String, String>, Own>()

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
        write(view, mapOf(ItemEdits.PROGRESS to value), mapOf(ItemEdits.PROGRESS to over(view, ItemEdits.PROGRESS)))
    }

    fun typeReminder(itemId: String, date: String, time: String) {
        reminderDraft.value = ReminderDraft(itemId, date, time)
        refused.value = null
    }

    /**
     * Whether the due time of [itemId] is being typed. Its reminders are then not edited: the save moves the array it
     * drew, and an edit of it on the side would make this device's own save a conflict.
     */
    fun typingDue(itemId: String): Boolean = dueDraft.value?.itemId == itemId

    /** Adds the reminder typed for [view] after its own. */
    fun addReminder(view: UserData.ItemView) {
        if (typingDue(view.id)) return refuse(view.id, ItemEdits.Refusal.DUE_OPEN)
        val draft = reminderDraft.value?.takeIf { it.itemId == view.id } ?: return refuse(view.id, ItemEdits.Refusal.NOT_A_TIME)
        val at = ItemEdits.typedInstant(draft.date, draft.time) ?: return refuse(view.id, ItemEdits.Refusal.NOT_A_TIME)
        val over = remindersOver(view)
        val held = ItemEdits.held(JsonObject(mapOf("reminders" to over))) ?: return
        writeReminders(view, over, ItemEdits.added(held, at)) { if (it == Written.STORED) reminderDraft.compareAndSet(draft, null) }
    }

    fun removeReminder(view: UserData.ItemView, at: Instant) {
        if (typingDue(view.id)) return refuse(view.id, ItemEdits.Refusal.DUE_OPEN)
        val over = remindersOver(view)
        val held = ItemEdits.held(JsonObject(mapOf("reminders" to over))) ?: return
        writeReminders(view, over, ItemEdits.removed(held, at))
    }

    /** Starts typing a new due time for [view], from the one it shows, its reminders moving with it. */
    fun startDue(view: UserData.ItemView) {
        val item = AgendaList.itemOf(view)
        val dueJson = over(view, ItemEdits.DUE)
        val drawn = Drawn(dueJson, ItemEdits.dateValue(dueJson) ?: item?.dueAt, item?.allDay == true, remindersOver(view))
        val (date, time) = ItemEdits.dueText(drawn.due)
        dueDraft.value = DueDraft(view.id, date, time, moveReminders = true, drawn = drawn)
        refused.value = null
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
        val drawn = draft.drawn
        return ItemEdits.dueChange(
            drawn.due,
            drawn.allDay,
            drawn.held,
            drawn.readable,
            draft.date,
            draft.time,
            draft.moveReminders,
        )
    }

    /**
     * Saves the due time typed for [view] in one patch with the reminders it moves, as the Hub's Item form does, over
     * what [startDue] drew; a due time left as drawn writes nothing and closes the typing.
     */
    fun saveDue(view: UserData.ItemView) {
        if (dueDraft.value?.saving == true) return
        val plan = when (val change = plan(view)) {
            null -> return refuse(view.id, ItemEdits.Refusal.NOT_A_TIME)
            ItemEdits.DueChange.Unchanged -> return cancelDue()
            is ItemEdits.DueChange.Refused -> return refuse(view.id, change.why)
            is ItemEdits.DueChange.Saves -> change.move
        }
        val draft = dueDraft.value ?: return
        val drawn = draft.drawn
        val changes = mutableMapOf(ItemEdits.DUE to ItemEdits.json(plan.to))
        val seen = mutableMapOf(ItemEdits.DUE to drawn.dueJson)
        plan.reminders?.let { moved ->
            when (val checked = ItemEdits.checked(moved)) {
                is ItemEdits.Checked.Ok -> {
                    changes[ItemEdits.REMINDERS] = ItemEdits.json(checked.reminders)
                    seen[ItemEdits.REMINDERS] = drawn.remindersJson
                }
                is ItemEdits.Checked.Refused -> return refuse(view.id, checked.why)
            }
        }
        val saving = draft.copy(saving = true)
        dueDraft.value = saving
        write(view, changes, seen) { outcome ->
            when (outcome) {
                Written.STORED -> dueDraft.compareAndSet(saving, null)
                Written.FAILED, Written.BROKEN -> dueDraft.compareAndSet(saving, draft)
                Written.GONE -> Unit
            }
        }
    }

    /** Queues the reminders [checked] allows over the array [over], or says why it refused them. */
    private fun writeReminders(view: UserData.ItemView, over: JsonElement, checked: ItemEdits.Checked, ended: (Written) -> Unit = {}) {
        when (checked) {
            is ItemEdits.Checked.Ok -> {
                refused.value = null
                write(view, mapOf(ItemEdits.REMINDERS to ItemEdits.json(checked.reminders)), mapOf(ItemEdits.REMINDERS to over), ended)
            }
            is ItemEdits.Checked.Refused -> refuse(view.id, checked.why)
        }
    }

    /**
     * Ends the typing of a due time and a reminder, and what was refused: the Item screen closed, another Item opened or
     * the tab left. A screen made again, as turned or folded, keeps them, as the model outlives it.
     */
    fun clear() {
        dueDraft.value = null
        reminderDraft.value = null
        refused.value = null
    }

    fun dismissFailed(itemId: String) = failing.update { it - itemId }

    /** Tells of a write of [itemId] the store failed, this editor's or a check of the list's. */
    fun tellFailed(itemId: String) = failing.update { it + itemId }

    private fun remindersOver(view: UserData.ItemView): JsonElement = over(view, ItemEdits.REMINDERS)

    /** What an edit of [key] pressed on [view] goes over ([own]). */
    private fun over(view: UserData.ItemView, key: String): JsonElement {
        val drawn = ItemEdits.valueOf(view.row, key)
        val mine = own[view.id to key] ?: return drawn
        if (mine.pressedOn === view || (!mine.stored && drawn == mine.over)) return mine.wrote
        own.remove(view.id to key, mine)
        return drawn
    }

    private fun refuse(itemId: String, why: ItemEdits.Refusal) {
        refused.value = Refused(itemId, why)
    }

    /**
     * Queues [changes] over [seen] and tells [ended] how the write ended, which ends what was typed for it once it is
     * stored: a write the store failed keeps it for the next press (#205), and was never this editor's, so that press
     * goes over what the screen draws.
     */
    private fun write(view: UserData.ItemView, changes: Map<String, JsonElement>, seen: Map<String, JsonElement>, ended: (Written) -> Unit = {}) {
        val mine = changes.map { (key, to) -> (view.id to key) to Own(seen[key] ?: JsonNull, to, view) }.toMap()
        own.putAll(mine)
        dismissFailed(view.id)
        scope.launch {
            try {
                val outcome = written { data.patch(EntityRef(MutableEntity.ITEM, view.id), changes, seen) }
                if (outcome.failed) {
                    mine.forEach { (at, kept) -> own.remove(at, kept) }
                    tellFailed(view.id)
                }
                ended(outcome)
            } finally {
                mine.values.forEach { it.stored = true }
            }
        }
    }

    private fun fieldsOf(view: UserData.ItemView): JsonObject = view.row["fields"] as? JsonObject ?: JsonObject(emptyMap())
}

