package campuslife.android.ui

import campuslife.android.agenda.ItemCreate
import campuslife.android.agenda.ItemEdits
import campuslife.android.data.UserData
import campuslife.wire.ItemData
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The "할 일" tab's create form (#117 decision 7) as the tab's edit state: what is typed lives here, so a screen made
 * again keeps it, and it ends with [cancel], a stored save, or the tab left ([clear]). An Item opened over it sets it
 * aside for the next [start] (#15 decision 15). A save queues
 * every Item of [ItemCreate.check] in one local transaction ([create], [UserData.createAll]) or, refused, queues none
 * and says why.
 *
 * A save ends on the form it was pressed on, by its [Form.id] (#205): stored, it closes that form; failed, as on a full
 * disk, it says so on that form ([Form.failed]) or, the form closed meanwhile, on the tab ([lost]). While it is stored
 * that form takes no typing ([savingForm]), and a form opened meanwhile does.
 */
class ItemCreator(
    private val create: (List<ItemData>) -> List<String>,
    private val scope: CoroutineScope,
    /** Told that the form is opened, so that what may not be open with it closes. */
    private val onStart: () -> Unit = {},
) {
    /** The reminder being typed into the form, on Seoul's clock. */
    data class Reminder(val date: String = "", val time: String = "")

    /** A form open: [id] tells it from one opened after it, and the rest is what was typed and said on it. */
    data class Form(
        val id: Long,
        val draft: ItemCreate.Draft,
        val reminder: Reminder = Reminder(),
        val refusal: ItemCreate.Refusal? = null,
        /** Its last save the store failed; the form is as it was typed. */
        val failed: Boolean = false,
    )

    /** A save the store failed after its form closed: the title of its first Item, and how many it made. */
    data class Lost(val title: String, val count: Int)

    private val opened = MutableStateFlow<Form?>(null)

    /** The form an Item was opened over ([setAside]). */
    private var aside: Form? = null
    private val forms = AtomicLong()
    private val saving = MutableStateFlow<Long?>(null)
    private val losing = MutableStateFlow<Lost?>(null)

    /** The form as typed; null while none is open. */
    val form: StateFlow<Form?> = opened.asStateFlow()

    /** The id of the form whose save is being stored, one at a time: another press makes nothing. */
    val savingForm: StateFlow<Long?> = saving.asStateFlow()

    /** The last save that failed after its form closed; neither a form closed nor the tab left ends it, [dismissLost] does. */
    val lost: StateFlow<Lost?> = losing.asStateFlow()

    /** Opens the form: the one an Item was opened over, as it was typed, or else a blank one. */
    fun start() {
        onStart()
        val kept = aside
        aside = null
        opened.update { it ?: kept ?: Form(forms.incrementAndGet(), ItemCreate.Draft()) }
    }

    /**
     * Ends the form as an Item opens, and keeps what was typed for the next [start]: a row beside the form is pressed by
     * mistake, and nothing else tells of a form that was never saved. One being saved is not kept, as it would be made a
     * second time; [lost] tells if it fails. One whose save just [Form.failed] is, though [saving] may still name it.
     */
    fun setAside() {
        // Read before the form is taken: a save that ends between the two has closed the form, or failed on it.
        val storing = saving.value
        val form = opened.getAndUpdate { null } ?: return
        val typed = form.draft != ItemCreate.Draft() || form.reminder != Reminder()
        aside = form.takeIf { typed && (it.id != storing || it.failed) }
    }

    fun type(change: (ItemCreate.Draft) -> ItemCreate.Draft) = typing { it.copy(draft = change(it.draft), refusal = null) }

    fun typeReminder(date: String, time: String) = typing { it.copy(reminder = Reminder(date, time)) }

    /** Adds the reminder typed to the form; a repeat takes none, as on the Hub. */
    fun addReminder() = typing { form ->
        val draft = form.draft
        val at = ItemEdits.typedInstant(form.reminder.date, form.reminder.time)
        when {
            draft.repeat -> form.copy(refusal = ItemCreate.Refusal.REMINDERS_ON_REPEAT)
            at == null -> form.copy(refusal = ItemCreate.Refusal.NOT_A_TIME)
            at in draft.reminders -> form.copy(refusal = ItemCreate.Refusal.REMINDER_TWICE)
            else -> form.copy(draft = draft.copy(reminders = draft.reminders + at), reminder = Reminder(), refusal = null)
        }
    }

    fun removeReminder(at: Instant) = type { it.copy(reminders = it.reminders - at) }

    /** Stores the Items the form makes; false, with its refusal, when it makes none or a save is being stored. */
    fun save(): Boolean {
        val form = opened.value ?: return false
        val made = when (val checked = ItemCreate.check(form.draft)) {
            is ItemCreate.Checked.Refused -> {
                typing { it.copy(refusal = checked.why) }
                return false
            }
            is ItemCreate.Checked.Ok -> checked.items
        }
        if (!saving.compareAndSet(expect = null, update = form.id)) return false
        opened.update { open -> if (open != null && open.id == form.id) open.copy(failed = false) else open }
        scope.launch {
            try {
                ended(form.id, made, stored = written { create(made) } == Written.STORED)
            } finally {
                saving.value = null
            }
        }
        return true
    }

    /** Ends the form open and what was typed into it; with none open, one set aside stays so. */
    fun cancel() {
        opened.value = null
    }

    /** Ends the form and what was typed into it, one set aside too. */
    fun clear() {
        opened.value = null
        aside = null
    }

    fun dismissLost() {
        losing.value = null
    }

    /** Changes the form open, unless it is the one being stored. */
    private fun typing(change: (Form) -> Form) {
        opened.update { open -> if (open == null || open.id == saving.value) open else change(open) }
    }

    /** The save pressed on the form [id] ended: on that form while it is open, and else, failed, on the tab. */
    private fun ended(id: Long, made: List<ItemData>, stored: Boolean) {
        val before = opened.getAndUpdate { open ->
            when {
                open == null || open.id != id -> open
                stored -> null
                else -> open.copy(failed = true)
            }
        }
        if (!stored && before?.id != id) losing.value = Lost(made.first().title, made.size)
    }
}
