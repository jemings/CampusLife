package campuslife.android.ui

import android.os.Bundle
import campuslife.android.agenda.AgendaList
import campuslife.android.agenda.ItemEdits
import campuslife.android.cards.StudyCourse
import campuslife.android.data.EntityRef
import campuslife.android.data.Review
import campuslife.android.data.UserData
import campuslife.wire.MutableEntity
import campuslife.wire.Progress
import campuslife.wire.wireJson
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/**
 * The "할 일" tab (#117): the list of decision 3, the check of decision 4, and the Item [openItem], which the list reports
 * and never opens itself (#15). Writes go through [data] in [scope], whose
 * write hook plans the alarms again at once (decision 1).
 */
class AgendaModel(
    private val data: UserData,
    private val clock: Clock,
    private val scope: CoroutineScope,
    /** The day the list is bucketed by: anew on a new day with no data change. */
    private val today: Today = Today(clock),
    /** What the Capture an Item was made of says beyond its body ([Review.beyondBody]). */
    val beyondBody: (itemId: String) -> String? = { null },
) {
    /**
     * The check "되돌리기" takes back. It is "right after" it (decision 4) until [until] on the injected clock, the tab left,
     * another progress chosen or another check, and as long as what it wrote stands: a check that was not stored, met a
     * conflict or was refused leaves nothing to take back (#239 decision 4).
     */
    class Undo internal constructor(val itemId: String, val until: Instant) {
        /** What the check wrote, once it is stored. */
        internal val wrote = MutableStateFlow<UserData.Wrote?>(null)
    }

    private val opened = MutableStateFlow<String?>(null)

    /** Guards [returning], so that what is put back late does not go over what was opened since. */
    private val lock = Any()

    /** What [putBack] is to open yet. */
    private var returning: Place? = null

    private val undoing = MutableStateFlow<Undo?>(null)
    private var expiry: Job? = null

    /** The tab's writes, the list's and the Item screen's: one at a time, in the order pressed (#239 decision 2). */
    private val writes = InOrder(scope)

    init {
        scope.launch {
            undoing.collectLatest { undo ->
                if (undo == null) return@collectLatest
                val made = undo.wrote.filterNotNull().first()
                data.observeStands(item(undo.itemId), made, PROGRESS).first { !it }
                undoing.compareAndSet(undo, null)
            }
        }
    }

    /** The Items as shown; null until the first read. */
    val items: StateFlow<List<UserData.ItemView>?> = data.observeItems().stateIn(scope, SharingStarted.Eagerly, null)

    /** The ids of the Items whose Mutation from this device lost a key to another device's value (decision 5). */
    val conflicted: StateFlow<Set<String>> = data.observeConflicted().map { it.keys }.stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** The Item screen's edits of progress, reminders and the due time (#117 decisions 6, 9). */
    val editor = ItemEditor(data, writes, onProgress = ::endUndo)

    /**
     * The tab's form (#117 decision 7). That of a new Item open means no Item open, and an Item opened ends it (#15 decision
     * 15); that which changes the Item open is over it.
     */
    val creator = ItemCreator(data::createAll, scope, onStart = ::closeItem, store = ::change, onChangeLost = editor::tellFailed, hasCourse = ::hasCourse)

    /** The courses an assignment or an exam may be of. */
    val courses: StateFlow<List<StudyCourse>> = data.observeCourses().stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Whether the course [id] may be chosen now: one in the trash is not. */
    fun hasCourse(id: String): Boolean = courses.value.any { it.id == id }

    /** The list as shown today in Seoul; null until the first read. */
    val list: StateFlow<AgendaList?> = combine(items, conflicted, today.days) { shown, lost, today ->
        shown?.let { AgendaList.of(it, lost, today) }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The id of the Item the tab shows, over the list or beside it; null while none is open. */
    val openItem: StateFlow<String?> = opened.asStateFlow()

    /** The check just made, which "되돌리기" takes back; null when there is none. */
    val lastCheck: StateFlow<Undo?> = undoing.asStateFlow()

    /** Opens [itemId]; what the editor was typing for another stays until it types for this one ([ItemEditor.leave]). */
    fun open(itemId: String) {
        synchronized(lock) {
            returning = null
            if (opened.value != itemId) editor.leave()
            creator.setAside()
            opened.value = itemId
        }
    }

    /**
     * Closes what is open, the form or the Item under it, as the back key does (#15 decision 19): what is typed is there as
     * it opens again (D55). An Item closed leaves the form it was opened over set aside, as does a second press that comes
     * before the screen shows the first.
     */
    fun close() = if (opened.value != null && creator.form.value?.of == null) closeItem() else creator.setAside()

    private fun closeItem() = synchronized(lock) {
        returning = null
        editor.leave()
        opened.value = null
    }

    /** The tab is left: "되돌리기" ends with it, and what is typed, on the Item screen or a form, does not (D55). */
    fun leave() {
        forgetUndo()
        editor.leave()
        creator.leave()
    }

    /** What is open on the tab: the Item, and whether a form is, over it or else of a new one. */
    data class Place(val itemId: String? = null, val hasForm: Boolean = false)

    /** What is open now, or [returning], for the search to [putBack] once the Item it opens here is closed. */
    fun place(): Place = synchronized(lock) { returning ?: Place(opened.value, creator.form.value != null) }

    /**
     * Closes what is open now and opens what was at [place], as the user would: the Item is pressed again, and then "고치기" when
     * something typed waits there. At once, or in the first moments of a process as soon as the Items and the forms are read.
     */
    fun putBack(place: Place) {
        creator.setAside()
        closeItem()
        synchronized(lock) { returning = place }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            creator.restored()
            reopen(place, items.filterNotNull().first())
        }
    }

    /** Opens what was at [place], unless something else was opened since, of the Items [shown] now: one in the trash, or gone, is not opened. */
    private fun reopen(place: Place, shown: List<UserData.ItemView>) = synchronized(lock) {
        if (returning !== place) return
        returning = null
        if (place.itemId == null) {
            if (place.hasForm && null in creator.waiting.value) creator.start()
            return
        }
        val view = shown.firstOrNull { it.id == place.itemId } ?: return
        open(view.id)
        if (place.hasForm && view.id in creator.waiting.value) creator.change(view)
    }

    /** What is typed on the forms ([ItemCreator.restore]). */
    fun restore(saved: Bundle) = creator.restore(saved, data::itemOrTrashed)

    /** The tab shows again, as the screen resumes: the day is read again from the clock. */
    fun lookAgain() = today.lookAgain()

    /**
     * Marks [row] completed over the progress it showed (decision 4); "되돌리기" puts back what the check went over for
     * [UNDO_FOR] after, until the tab is left ([forgetUndo]) or the next check. Pressed again before the row shows it, it is
     * the same check.
     */
    fun check(row: AgendaList.Row) {
        if (!row.checkable || row.checked) return
        val undo = Undo(row.itemId, clock.instant().plus(UNDO_FOR))
        undoing.value = undo
        expiry?.cancel()
        expiry = scope.launch {
            delay(UNDO_FOR.toMillis())
            undoing.compareAndSet(undo, null)
        }
        write(row.itemId, ended = { made ->
            if (made == null) undoing.compareAndSet(undo, null) else undo.wrote.value = made
        }) { set(row, Progress.COMPLETED) }
    }

    /** The tab is left: the check is no longer "right after". */
    fun forgetUndo() {
        undoing.value = null
    }

    /** Takes a completed [row] back to planned: in_progress or blocked before it is not known here (decision 4). */
    fun uncheck(row: AgendaList.Row) {
        if (!row.checkable || !row.checked) return
        undoing.value = null
        write(row.itemId) { set(row, Progress.PLANNED) }
    }

    /** The progress of [itemId] was set after its check: what the check wrote is no longer there to take back. */
    private fun endUndo(itemId: String) {
        undoing.update { undo -> undo?.takeUnless { it.itemId == itemId } }
    }

    /** Puts back the progress the last check went over, as it is there now ([UserData.takeBack]). */
    fun undo() {
        val undo = undoing.getAndUpdate { null } ?: return
        // A timer that ran late, as on a phone asleep, still lets no late undo through.
        if (!clock.instant().isBefore(undo.until)) return
        // The check is before this in [writes]: by then it is stored, or there is nothing to take back.
        write(undo.itemId) { undo.wrote.value?.also { data.takeBack(item(undo.itemId), it, PROGRESS) } }
    }

    /** Runs [store] after the writes pressed before it. One the store fails is told as the editor's writes of the Item are (#205). */
    private fun write(itemId: String, ended: (UserData.Wrote?) -> Unit = {}, store: () -> UserData.Wrote?) {
        editor.dismissFailed(itemId)
        writes.add {
            var made: UserData.Wrote? = null
            val outcome = written { made = store() }
            // First what the write leaves: "되돌리기" still there as the failure is told, the list would go to its line.
            ended(made)
            if (outcome.failed) editor.tellFailed(itemId)
        }
    }

    private fun set(row: AgendaList.Row, to: Progress): UserData.Wrote? {
        val value = wireJson.encodeToJsonElement(Progress.serializer(), to)
        return data.patch(item(row.itemId), UserData.Drawn(mapOf(PROGRESS to row.shownProgress), row.mark)) { mapOf(PROGRESS to value) }
    }

    private fun change(view: UserData.ItemView, values: Map<String, JsonElement>) {
        data.patch(item(view.id), UserData.Drawn(values.mapValues { (key) -> ItemEdits.valueOf(view.row, key) }, view.mark)) { values }
    }

    private fun item(id: String) = EntityRef(MutableEntity.ITEM, id)

    companion object {
        /** How long after a check "되돌리기" stays: a snackbar's while. */
        val UNDO_FOR: Duration = Duration.ofSeconds(10)

        private const val PROGRESS = "fields.progress"
    }
}
