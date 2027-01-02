package campuslife.android.ui

import android.os.Bundle
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.Thing
import campuslife.android.search.Hit
import campuslife.android.ui.MaterialsModel.Step
import campuslife.wire.ItemKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * What is open in the search. Its [lectures] and its [stock] are its own, so that what is open on "강의" and "자료" stays as it is
 * and what plays here ends with it. An Item opens on [agenda], whose forms are where all that is typed over an Item waits, and
 * what the tab had open is put back after it, and so it is with a note on [notes].
 */
class SearchDetails(
    private val agenda: AgendaModel,
    val lectures: LecturesModel,
    val stock: StockModel,
    private val scope: CoroutineScope,
    private val notes: NotesModel,
) : SearchModel.Details {
    /** What "할 일" had open before an Item was opened here; null while none is. */
    private var tab: AgendaModel.Place? = null

    /** The note open here, and the one "노트" had open [before] it, null for none. */
    private data class NoteHere(val id: String, val before: String?)

    private var note: NoteHere? = null

    /** Guards [viewing]: a file closed before it was read is not opened after. */
    private val lock = Any()
    private var viewing: Job? = null

    /** The app was left while [viewing] looks for the file (#179 decision 4). */
    private var isHushed = false

    private val evidence = listOf(lectures.evidence, stock.evidence)

    /** An original is being written where the user chose: a close would leave unsaid how that went. */
    private val EvidenceModel.isWriting: Boolean get() = material.value?.step == Step.Saving

    override fun open(key: String, hit: Hit?): Boolean {
        if (evidence.any { it.saving() }) return false
        close()
        val (what, id) = Hit.ofKey(key)
        when {
            hit?.kind == ItemKind.LECTURE_SESSION -> lectures.open(Lecture(id, hit.title, hit.day, courseId = null))
            hit?.kind == ItemKind.NOTE -> {
                note = NoteHere(id, before = notes.open.value?.id)
                notes.open(id)
            }
            what == Hit.What.ITEM -> {
                tab = agenda.place()
                agenda.open(id)
            }
            what == Hit.What.FILE || what == Hit.What.SHARED -> view(id)
            else -> Unit
        }
        return true
    }

    /** Opens the file [id] as its row is read. */
    private fun view(id: String) = synchronized(lock) {
        isHushed = false
        viewing = scope.launch(start = CoroutineStart.LAZY) {
            val file = stock.stock.mapNotNull { here -> here?.things?.firstOrNull { it is Thing.File && it.id == id } as? Thing.File }.first()
            synchronized(lock) {
                if (viewing !== coroutineContext.job || file.opens == null) return@launch
                if (isHushed) stock.evidence.viewHushed(file.entry) else stock.evidence.view(file.entry)
            }
        }.also { it.start() }
    }

    override fun back(): Boolean = when {
        evidence.any { it.isWriting } -> true
        tab != null && agenda.creator.form.value != null -> true.also { agenda.close() }
        else -> false
    }

    override fun close() {
        synchronized(lock) {
            viewing?.cancel()
            viewing = null
        }
        if (!lectures.evidence.isWriting) {
            lectures.close()
            lectures.leave()
        }
        if (!stock.evidence.isWriting) {
            stock.evidence.close()
            stock.evidence.dismissRefused()
        }
        tab?.let(agenda::putBack)
        tab = null
        note?.let { if (it.before == null) notes.close() else notes.open(it.before) }
        note = null
    }

    override fun gone() {
        if (tab?.itemId == agenda.openItem.value) tab = tab?.let { AgendaModel.Place() }
        note = note?.let { if (it.before == it.id) it.copy(before = null) else it }
        close()
    }

    override fun hush() = synchronized(lock) {
        isHushed = true
        evidence.forEach { it.hush() }
    }

    override fun saved() = Bundle().apply {
        putBundle(LECTURES, lectures.saved())
        putBundle(STOCK, stock.saved())
        tab?.let {
            putString(TAB_ITEM, it.itemId)
            putBoolean(TAB_HAS_FORM, it.hasForm)
            putBoolean(TAB, true)
        }
        note?.let {
            putString(NOTE, it.id)
            putString(NOTE_BEFORE, it.before)
        }
    }

    override fun restore(saved: Bundle) {
        saved.getBundle(LECTURES)?.let(lectures::restore)
        saved.getBundle(STOCK)?.let(stock::restore)
        if (saved.getBoolean(TAB)) tab = AgendaModel.Place(saved.getString(TAB_ITEM), saved.getBoolean(TAB_HAS_FORM))
        note = saved.getString(NOTE)?.let { NoteHere(it, saved.getString(NOTE_BEFORE)) }
    }

    private companion object {
        const val LECTURES = "lectures"
        const val STOCK = "stock"
        const val TAB = "tab"
        const val NOTE = "note"
        const val NOTE_BEFORE = "note_before"
        const val TAB_ITEM = "tab_item"
        const val TAB_HAS_FORM = "tab_has_form"
    }
}
