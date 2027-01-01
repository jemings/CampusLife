package campuslife.android.ui

import android.os.Bundle
import campuslife.android.agenda.ItemChange
import campuslife.android.agenda.ItemCreate
import campuslife.android.agenda.ItemEdits
import campuslife.android.data.UserData
import campuslife.wire.ItemData
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/**
 * The "할 일" tab's form as the tab's edit state (#117 decision 7), which makes an Item or changes one (D55): what is typed
 * lives here, so a screen made again keeps it, and it ends with [cancel] or a stored save, and not with the tab left ([leave]).
 * An Item opened over it sets it aside for the next [start] or [change] of the same Item (#15 decision 15). A save stores
 * every Item of [ItemCreate.check] in one local transaction ([create], [UserData.createAll]), or what [ItemChange.check]
 * finds typed otherwise ([store]), or, refused, nothing and says why.
 *
 * A save ends on the form it was pressed on, by its [Form.id] (#205): stored, it closes that form; failed, as on a full
 * disk, it says so on that form ([Form.failed]) or, the form closed meanwhile, on the tab ([lost]). While it is stored
 * that form takes no typing ([savingForm]), and a form opened meanwhile does.
 */
class ItemCreator(
    /** Stores the Items, about the lecture of that id when one is given. */
    private val create: (List<ItemData>, about: String?) -> List<String>,
    private val scope: CoroutineScope,
    /** Told that the form of a new Item is opened, so that what may not be open with it closes. */
    private val onStart: () -> Unit = {},
    private val store: (UserData.ItemView, Map<String, JsonElement>) -> Unit = { _, _ -> },
    /** Told of an Item whose change the store failed after its form closed. */
    private val onChangeLost: (itemId: String) -> Unit = {},
    /** A new form before anything is typed on it. */
    private val blank: ItemCreate.Draft = ItemCreate.Draft(),
    /** Whether the course of an id is there to be chosen: one in the trash is not. */
    private val hasCourse: (id: String) -> Boolean = { true },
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
        /** The Item it changes, as it was drawn; null for a new one. */
        val of: UserData.ItemView? = null,
        /** What it opened with. */
        internal val began: ItemCreate.Draft = draft,
    ) {
        /** What tells it from another set aside: the Item it changes, or the lecture its card is for; null for any other new one. */
        val key: String? get() = of?.id ?: draft.lecture?.id

        /** Whether anything was typed on it. */
        val isTyped: Boolean get() = reminder != Reminder() || draft != began

        /** What is typed, without a course that was chosen and [has] says is gone; the one its Item came with stays. */
        internal fun withCourse(has: (id: String) -> Boolean): ItemCreate.Draft =
            if (draft.courseId == null || has(draft.courseId) || (of != null && draft.courseId == began.courseId)) draft else draft.copy(courseId = null)
    }

    /** A save the store failed after its form closed: the title of its first Item, and how many it made. */
    data class Lost(val title: String, val count: Int)

    private val opened = MutableStateFlow<Form?>(null)

    /** The forms an Item was opened over ([setAside]), by [Form.key]. */
    private val aside = MutableStateFlow<Map<String?, Form>>(emptyMap())
    private val forms = AtomicLong()

    @Volatile
    private var restoring: List<Job> = emptyList()

    /** Nothing was opened, or set aside, since [restore]. */
    @Volatile
    private var isAsRestored = false
    private val saving = MutableStateFlow<Long?>(null)
    private val losing = MutableStateFlow<Lost?>(null)

    /** The form as typed; null while none is open. */
    val form: StateFlow<Form?> = opened.asStateFlow()

    /** The id of the form whose save is being stored, one at a time: another press makes nothing. */
    val savingForm: StateFlow<Long?> = saving.asStateFlow()

    /** The last save that failed after its form closed; neither a form closed nor the tab left ends it, [dismissLost] does. */
    val lost: StateFlow<Lost?> = losing.asStateFlow()

    /** The forms set aside, by [Form.key], each with something typed: what opens one again says that it waits. */
    val waiting: StateFlow<Map<String?, Form>> = aside.asStateFlow()

    /** Opens the form: the one an Item was opened over, as it was typed, or else [from]. */
    fun start(from: ItemCreate.Draft = blank) {
        onStart()
        begin(Form(forms.incrementAndGet(), from))
    }

    /** Opens the form over [view] to change it, as it stands or as it was typed before. */
    fun change(view: UserData.ItemView) = begin(Form(forms.incrementAndGet(), ItemChange.draftOf(view), of = view))

    private fun begin(new: Form) {
        val open = opened.value
        if (open != null && open.key == new.key) return
        setAside()
        val kept = aside.value[new.key]
        aside.update { it - new.key }
        opened.value = when {
            kept == null -> new
            kept.of == null || new.of == null -> kept
            else -> new.copy(draft = ItemChange.retyped(kept.draft, drawn = ItemChange.draftOf(kept.of), now = new.draft), reminder = kept.reminder)
        }
    }

    /** What is typed and not stored, for a process the system kills to leave behind ([restore]); null for nothing. */
    fun saved(): Bundle? = typed().toBundle(open = opened.value)

    /** Takes up what [saved] gave, over the Items and the lectures as [find] has them; over one that is gone since, nothing. */
    fun restore(saved: Bundle, find: (itemId: String) -> UserData.ItemView? = { null }) {
        isAsRestored = true
        restoring = typedOf(saved).mapNotNull { form ->
            val over = form.of ?: form.draft.lecture?.id
            if (over == null) null.also { restore(form, form.draft, form.began) } else scope.launch { find(over)?.let { restore(form, it) } }
        }
    }

    /** Waits until all that [restore] was given is open or set aside. */
    internal suspend fun restored() = restoring.joinAll()

    private fun restore(saved: TypedForm, found: UserData.ItemView) =
        if (saved.of == null) restore(saved, saved.draft, saved.began) else restore(saved, saved.over(found), ItemChange.draftOf(found), found)

    /** One that was open is set aside when another was opened since. */
    private fun restore(saved: TypedForm, draft: ItemCreate.Draft, began: ItemCreate.Draft, view: UserData.ItemView? = null) {
        val form = Form(forms.incrementAndGet(), draft, saved.reminder, of = view, began = began)
        val isOpen = saved.isOpen && isAsRestored && opened.compareAndSet(null, form)
        if (!isOpen) aside.update { mapOf(form.key to form) + it }
        // [setAside] came between the two, and found nothing open.
        if (isOpen && !isAsRestored) setAside()
    }

    /** Ends what is typed over an Item, or for a lecture, that is not [here] any more: it was deleted for good. */
    fun forget(here: (itemId: String) -> Boolean) {
        fun isOver(key: String?) = key != null && !here(key)
        opened.update { form -> form?.takeUnless { isOver(it.key) } }
        aside.update { forms -> forms.filterKeys { !isOver(it) } }
    }

    /** What is typed and not stored: the form open first, and those set aside. */
    internal fun typed(): List<Form> = (listOfNotNull(opened.value) + aside.value.values).filter { isUnsaved(it, saving.value) }

    private fun isUnsaved(form: Form, storing: Long?): Boolean = form.isTyped && (form.id != storing || form.failed)

    /**
     * Ends the form as an Item opens, and keeps what was typed for the next [start] or [change]: a row beside the form is pressed by
     * mistake, and nothing else tells of a form that was never saved. One being saved is not kept, as it would be made a
     * second time; [lost] tells if it fails. One whose save just [Form.failed] is, though [saving] may still name it.
     */
    fun setAside() {
        isAsRestored = false
        // Read before the form is taken: a save that ends between the two has closed the form, or failed on it.
        val storing = saving.value
        val form = opened.getAndUpdate { null } ?: return
        aside.update { if (isUnsaved(form, storing)) it + (form.key to form) else it - form.key }
    }

    fun type(change: (ItemCreate.Draft) -> ItemCreate.Draft) = typing { it.copy(draft = change(it.draft), refusal = null) }

    fun typeReminder(date: String, time: String) = typing { it.copy(reminder = Reminder(date, time)) }

    /** Adds the reminder typed to the form; a repeat takes none, as on the Hub. */
    fun addReminder() = typing { form ->
        val draft = form.draft
        val at = ItemEdits.typedInstant(form.reminder.date, form.reminder.time)
        when {
            draft.repeats -> form.copy(refusal = ItemCreate.Refusal.REMINDERS_ON_REPEAT)
            at == null -> form.copy(refusal = ItemCreate.refusalOf(ItemEdits.noTime(form.reminder.date, form.reminder.time)))
            at in draft.reminders -> form.copy(refusal = ItemCreate.Refusal.REMINDER_TWICE)
            else -> form.copy(draft = draft.copy(reminders = draft.reminders + at), reminder = Reminder(), refusal = null)
        }
    }

    fun removeReminder(at: Instant) = type { it.copy(reminders = it.reminders - at) }

    /** Stores what the form makes or changes; false, with its refusal, when it may not or a save is being stored. */
    fun save(): Boolean {
        val form = opened.value ?: return false
        val save = saveOf(form) { why -> typing { it.copy(refusal = why) } } ?: return false
        if (!saving.compareAndSet(expect = null, update = form.id)) return false
        opened.update { open -> if (open != null && open.id == form.id) open.copy(failed = false) else open }
        scope.launch {
            try {
                ended(form.id, save, stored = written(save.write) == Written.STORED)
            } finally {
                saving.value = null
            }
        }
        return true
    }

    /** What a save does, and what tells that it failed once its form is closed. */
    private class Save(val write: () -> Unit, val lose: () -> Unit)

    /** What saving [form] does; null when what is typed on it may not be saved, which [refuse] is told. */
    private fun saveOf(form: Form, refuse: (ItemCreate.Refusal) -> Unit): Save? {
        val draft = form.withCourse(hasCourse)
        val view = form.of ?: return when (val checked = ItemCreate.check(draft)) {
            is ItemCreate.Checked.Refused -> null.also { refuse(checked.why) }
            is ItemCreate.Checked.Ok -> Save({ create(checked.items, draft.lecture?.id) }) { losing.value = Lost(checked.items.first().title, checked.items.size) }
        }
        return when (val checked = ItemChange.check(view, draft)) {
            is ItemChange.Checked.Refused -> null.also { refuse(checked.why) }
            is ItemChange.Checked.Ok -> Save({ if (checked.values.isNotEmpty()) store(view, checked.values) }) { onChangeLost(view.id) }
        }
    }

    /** Ends the form open and what was typed into it; with none open, one set aside stays so. */
    fun cancel() {
        opened.value = null
    }

    /** The tab is left: a form nothing is typed on closes, and any other is there as the tab is back. */
    fun leave() = opened.update { open -> open?.takeIf { it.isTyped } }

    fun dismissLost() {
        losing.value = null
    }

    /** Changes the form open, unless it is the one being stored. */
    private fun typing(change: (Form) -> Form) {
        opened.update { open -> if (open == null || open.id == saving.value) open else change(open) }
    }

    /** The save pressed on the form [id] ended: on that form while it is open, and else, failed, on the tab. */
    private fun ended(id: Long, save: Save, stored: Boolean) {
        val before = opened.getAndUpdate { open ->
            when {
                open == null || open.id != id -> open
                stored -> null
                else -> open.copy(failed = true)
            }
        }
        if (!stored && before?.id != id) save.lose()
    }
}
