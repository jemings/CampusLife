package campuslife.android.ui

import campuslife.android.agenda.ItemCreate
import campuslife.android.agenda.ItemEdits
import campuslife.android.data.UserData
import campuslife.wire.ItemData
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The "할 일" tab's create form (#117 decision 7) as the tab's edit state: what is typed lives here, so a screen made
 * again keeps it, and it ends with [cancel], a stored save, opening an Item, or the tab left ([clear]). A save queues
 * every Item of [ItemCreate.check] in one local transaction ([create], [UserData.createAll]) or, refused, queues none
 * and says why. The form stays until the transaction is stored: one the store fails keeps it, and says so in [failed].
 */
class ItemCreator(private val create: (List<ItemData>) -> List<String>, private val scope: CoroutineScope) {
    /** The reminder being typed into the form, on Seoul's clock. */
    data class Reminder(val date: String = "", val time: String = "")

    data class Form(
        val id: Long,
        val draft: ItemCreate.Draft,
        val reminder: Reminder = Reminder(),
        val refusal: ItemCreate.Refusal? = null,
        val failed: Boolean = false,
    )

    data class Lost(val title: String, val count: Int)

    private val forming = MutableStateFlow<Form?>(null)
    private val savingForming = MutableStateFlow<Long?>(null)
    val form: StateFlow<Form?> = forming.asStateFlow()
    val savingForm: StateFlow<Long?> = savingForming.asStateFlow()
    val lost: StateFlow<Lost?> = MutableStateFlow<Lost?>(null).asStateFlow()

    fun dismissLost() = Unit

    private fun mirror() {
        forming.value = drafting.value?.let { Form(forms.get(), it, reminding.value, refused.value, failing.value) }
        savingForming.value = if (storing.value) forms.get() else null
    }

    private val drafting = MutableStateFlow<ItemCreate.Draft?>(null)
    private val reminding = MutableStateFlow(Reminder())
    private val refused = MutableStateFlow<ItemCreate.Refusal?>(null)
    private val storing = MutableStateFlow(false)

    /** Which form is open: one started anew while a save is stored is not the one the save closes. */
    private val forms = AtomicLong()
    private val failing = MutableStateFlow(false)

    /** The form as typed; null while it is not open. */
    val draft: StateFlow<ItemCreate.Draft?> = drafting.asStateFlow()
    val reminder: StateFlow<Reminder> = reminding.asStateFlow()
    val refusal: StateFlow<ItemCreate.Refusal?> = refused.asStateFlow()

    /** A save is being stored; another press makes nothing. */
    val saving: StateFlow<Boolean> = storing.asStateFlow()

    /** The last save the store failed, as on a full disk; the form is as it was typed. */
    val failed: StateFlow<Boolean> = failing.asStateFlow()

    fun start() {
        if (drafting.value != null) return
        forms.incrementAndGet()
        drafting.value = ItemCreate.Draft()
        mirror()
    }

    fun type(change: (ItemCreate.Draft) -> ItemCreate.Draft) {
        drafting.update { it?.let(change) }
        refused.value = null
        mirror()
    }

    fun typeReminder(date: String, time: String) {
        reminding.value = Reminder(date, time)
        mirror()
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
        mirror()
    }

    fun removeReminder(at: Instant) = type { it.copy(reminders = it.reminders - at) }

    /** Stores the Items the form makes; false, with [refusal], when it makes none or a save is being stored. */
    fun save(): Boolean {
        val draft = drafting.value ?: return false
        val checked = ItemCreate.check(draft)
        if (checked is ItemCreate.Checked.Refused) {
            refuse(checked.why)
            return false
        }
        if (!storing.compareAndSet(expect = false, update = true)) return false
        failing.value = false
        val form = forms.get()
        scope.launch {
            try {
                create((checked as ItemCreate.Checked.Ok).items)
                if (forms.get() == form && drafting.value != null) clear()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failing.value = true
            } finally {
                storing.value = false
                mirror()
            }
        }
        mirror()
        return true
    }

    fun cancel() = clear()

    /** Ends the form and what was typed into it. */
    fun clear() {
        drafting.value = null
        reminding.value = Reminder()
        refused.value = null
        failing.value = false
        mirror()
    }

    private fun refuse(why: ItemCreate.Refusal) {
        refused.value = why
        mirror()
    }
}
