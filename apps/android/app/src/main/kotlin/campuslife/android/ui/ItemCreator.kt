package campuslife.android.ui

import campuslife.android.agenda.ItemCreate
import campuslife.android.agenda.ItemEdits
import campuslife.android.data.UserData
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The "할 일" tab's create form (#117 decision 7) as the tab's edit state: what is typed lives here, so a screen made
 * again keeps it, and it ends with [cancel], a save, or the tab left ([clear]). A save queues every Item of
 * [ItemCreate.check] in one local transaction ([UserData.createAll]) or, refused, queues none and says why.
 */
class ItemCreator(private val data: UserData, private val scope: CoroutineScope) {
    /** The reminder being typed into the form, on Seoul's clock. */
    data class Reminder(val date: String = "", val time: String = "")

    private val drafting = MutableStateFlow<ItemCreate.Draft?>(null)
    private val reminding = MutableStateFlow(Reminder())
    private val refused = MutableStateFlow<ItemCreate.Refusal?>(null)

    /** The form as typed; null while it is not open. */
    val draft: StateFlow<ItemCreate.Draft?> = drafting.asStateFlow()
    val reminder: StateFlow<Reminder> = reminding.asStateFlow()
    val refusal: StateFlow<ItemCreate.Refusal?> = refused.asStateFlow()

    fun start() {
        if (drafting.value == null) drafting.value = ItemCreate.Draft()
    }

    fun type(change: (ItemCreate.Draft) -> ItemCreate.Draft) {
        drafting.update { it?.let(change) }
        refused.value = null
    }

    fun typeReminder(date: String, time: String) {
        reminding.value = Reminder(date, time)
    }

    /** Adds the reminder typed to the form; a repeat takes none, as on the Hub. */
    fun addReminder() {
        val draft = drafting.value ?: return
        if (draft.repeat) return refuse(ItemCreate.Refusal.REMINDERS_ON_REPEAT)
        val typed = reminding.value
        val at = ItemEdits.typedInstant(typed.date, typed.time) ?: return refuse(ItemCreate.Refusal.NOT_A_TIME)
        if (at in draft.reminders) return refuse(ItemCreate.Refusal.REMINDER_TWICE)
        type { it.copy(reminders = it.reminders + at) }
        reminding.value = Reminder()
    }

    fun removeReminder(at: Instant) = type { it.copy(reminders = it.reminders - at) }

    /** Queues the Items the form makes; false, with [refusal], when it makes none. */
    fun save(): Boolean {
        val draft = drafting.value ?: return false
        return when (val checked = ItemCreate.check(draft)) {
            is ItemCreate.Checked.Refused -> {
                refuse(checked.why)
                false
            }
            is ItemCreate.Checked.Ok -> {
                clear()
                scope.launch { data.createAll(checked.items) }
                true
            }
        }
    }

    fun cancel() = clear()

    /** Ends the form and what was typed into it. */
    fun clear() {
        drafting.value = null
        reminding.value = Reminder()
        refused.value = null
    }

    private fun refuse(why: ItemCreate.Refusal) {
        refused.value = why
    }
}
