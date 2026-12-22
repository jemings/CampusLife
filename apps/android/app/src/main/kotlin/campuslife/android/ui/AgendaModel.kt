package campuslife.android.ui

import campuslife.android.agenda.AgendaList
import campuslife.android.data.EntityRef
import campuslife.android.data.UserData
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.MutableEntity
import campuslife.wire.Progress
import campuslife.wire.wireJson
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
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
) {
    /**
     * What "되돌리기" puts back: the progress [before] as the row showed it, over the completed the check wrote. It is
     * "right after" the check (decision 4) until [until] on the injected clock, the tab left, or another check.
     */
    data class Undo(val itemId: String, val before: JsonElement, val until: Instant)

    private val opened = MutableStateFlow<String?>(null)
    private val undoing = MutableStateFlow<Undo?>(null)
    private var expiry: Job? = null
    private val looks = MutableStateFlow(0)

    /** The Items as shown; null until the first read. */
    val items: StateFlow<List<UserData.ItemView>?> = data.observeItems().stateIn(scope, SharingStarted.Eagerly, null)

    /** The ids of the Items whose Mutation from this device lost a key to another device's value (decision 5). */
    val conflicted: StateFlow<Set<String>> = data.observeConflicted().map { it.keys }.stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** The Item screen's edits of progress, reminders and the due time (#117 decisions 6, 9). */
    val editor = ItemEditor(data, scope, onProgress = ::endUndo)

    /** The tab's create form (#117 decision 7). It open means no Item open, and an Item opened ends it (#15 decision 15). */
    val creator = ItemCreator(data::createAll, scope, onStart = ::closeItem)

    /**
     * Today in Seoul: again at each Seoul midnight while the process lives, and each time the tab is looked at again
     * ([lookAgain]), as a sleeping phone's timer runs late. The list is bucketed anew on a new day with no data change.
     */
    private val days: Flow<LocalDate> = merge(midnights(), looks.map { today() }).distinctUntilChanged()

    /** The list as shown today in Seoul; null until the first read. */
    val list: StateFlow<AgendaList?> = combine(items, conflicted, days) { shown, lost, today ->
        shown?.let { AgendaList.of(it, lost, today) }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The id of the Item the tab shows, over the list or beside it; null while none is open. */
    val openItem: StateFlow<String?> = opened.asStateFlow()

    /** The check just made, which "되돌리기" takes back; null when there is none. */
    val lastCheck: StateFlow<Undo?> = undoing.asStateFlow()

    private val checkFailing = MutableStateFlow(false)

    /** The last check, uncheck or 되돌리기 the store failed, as on a full disk; the row is as it was (#205). */
    val checkFailed: StateFlow<Boolean> = checkFailing.asStateFlow()

    /** Opens [itemId]; another Item than the one open ends what the editor was typing (#117 PR4). */
    fun open(itemId: String) {
        if (opened.value != itemId) editor.clear()
        creator.setAside()
        opened.value = itemId
    }

    /**
     * Closes what is open, the Item or the create form, as the back key does (#15 decision 19). An Item closed leaves the
     * form it was opened over set aside.
     */
    fun close() = if (opened.value != null) closeItem() else creator.clear()

    private fun closeItem() {
        editor.clear()
        opened.value = null
    }

    /** The tab is left: "되돌리기" and what was being typed, on the Item screen or the create form, end with it. */
    fun leave() {
        forgetUndo()
        checkFailing.value = false
        editor.clear()
        creator.clear()
    }

    /** The tab shows again, as the screen resumes: the day is read again from the clock. */
    fun lookAgain() {
        looks.value += 1
    }

    /**
     * Marks [row] completed over the progress it showed (decision 4); "되돌리기" puts that back for [UNDO_FOR] after,
     * until the tab is left ([forgetUndo]) or the next check.
     */
    fun check(row: AgendaList.Row) {
        if (!row.checkable || row.checked) return
        val undo = Undo(row.itemId, row.shownProgress, clock.instant().plus(UNDO_FOR))
        undoing.value = undo
        expiry?.cancel()
        expiry = scope.launch {
            delay(UNDO_FOR.toMillis())
            undoing.compareAndSet(undo, null)
        }
        write(row.itemId, progress(Progress.COMPLETED), row.shownProgress)
    }

    /** The tab is left: the check is no longer "right after". */
    fun forgetUndo() {
        undoing.value = null
    }

    /** Takes a completed [row] back to planned: in_progress or blocked before it is not known here (decision 4). */
    fun uncheck(row: AgendaList.Row) {
        if (!row.checkable || !row.checked) return
        undoing.value = null
        write(row.itemId, progress(Progress.PLANNED), row.shownProgress)
    }

    /** The progress of [itemId] was set after its check: what the check wrote is no longer there to take back. */
    private fun endUndo(itemId: String) {
        undoing.update { undo -> undo?.takeUnless { it.itemId == itemId } }
    }

    /** Puts back the progress the last check wrote over, as that row showed it. */
    fun undo() {
        val undo = undoing.value ?: return
        undoing.value = null
        // A timer that ran late, as on a phone asleep, still lets no late undo through.
        if (!clock.instant().isBefore(undo.until)) return
        write(undo.itemId, undo.before, progress(Progress.COMPLETED))
    }

    /** A write not stored leaves nothing to take back. */
    private fun write(itemId: String, to: JsonElement, seen: JsonElement) {
        checkFailing.value = false
        scope.launch {
            val outcome = written { data.patch(EntityRef(MutableEntity.ITEM, itemId), mapOf(PROGRESS to to), mapOf(PROGRESS to seen)) }
            if (outcome == Written.STORED) return@launch
            endUndo(itemId)
            if (outcome == Written.FAILED) checkFailing.value = true
        }
    }

    private fun today(): LocalDate = LocalDate.now(clock.withZone(SEOUL))

    private fun midnights(): Flow<LocalDate> = flow {
        while (true) {
            val today = today()
            emit(today)
            val next = today.plusDays(1).atStartOfDay(SEOUL).toInstant()
            delay(Duration.between(clock.instant(), next).toMillis().coerceAtLeast(1))
        }
    }

    private fun progress(value: Progress): JsonElement = wireJson.encodeToJsonElement(Progress.serializer(), value)

    companion object {
        /** How long after a check "되돌리기" stays: a snackbar's while. */
        val UNDO_FOR: Duration = Duration.ofSeconds(10)

        private const val PROGRESS = "fields.progress"
        private val SEOUL: ZoneId = ZoneId.of(DISPLAY_ZONE)
    }
}
