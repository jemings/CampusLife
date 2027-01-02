package campuslife.android.ui

import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import campuslife.android.data.NoteDraft
import campuslife.android.data.NoteText
import campuslife.android.data.Notes
import campuslife.android.data.Notes.Outcome
import campuslife.android.data.Notes.Standing
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A note as it is written: [title] and [body] are the fields themselves, which are here and not on the screen, so that the cursor, what an
 * undo takes back and a syllable half composed are as they were after a fold, a store or another screen. Nothing sets them while it is open.
 */
class OpenNote internal constructor(val id: String, began: NoteText?, val title: TextFieldState, val body: TextFieldState) {
    /** What there is to say of it, above its text. */
    enum class Told {
        STORED,

        /** Neither its draft nor its note could be written: what is on the screen is all there is. */
        NOT_KEPT,

        /** Its note could not be written; its draft is. */
        NOT_STORED,
        TOO_LONG,

        /** Another has changed the note since it was typed on. */
        CHANGED,
        TRASHED,
    }

    private val saying = MutableStateFlow<Told?>(null)
    val told: StateFlow<Told?> = saying.asStateFlow()

    /** The words the note has in the store, which it is typed over; null while it has none. */
    @Volatile
    internal var began: NoteText? = began

    /** Another note has what is typed here, and this is stored no more. */
    @Volatile
    internal var isMoved = false

    /** The field that has the focus, and has it again as the screen is made again: at first the text of a new note. */
    internal var writing: TextFieldState? = body.takeIf { began == null }

    /** A screen has shown it, and the focus is the user's since. */
    internal var isShown = false

    internal val typed: NoteText get() = NoteText(title.text.toString(), body.text.toString())

    internal val draft: NoteDraft get() = NoteDraft(id, typed, began)

    /** What the list calls it while it is no note of the store. */
    val name: String get() = draft.wanted.title

    internal fun tell(what: Told?) {
        saying.value = what
    }

    internal companion object {
        fun of(draft: NoteDraft) = OpenNote(draft.id, draft.began, TextFieldState(draft.typed.title), TextFieldState(draft.typed.body))

        fun of(id: String, text: NoteText) = of(NoteDraft(id, text.shown(), began = text))
    }
}

/**
 * "노트" (D62): the list, and the note open over it or beside it, which a pane beside anything else may show as well. What is typed goes to
 * its draft [DRAFT_AFTER_MS] after, and to its note as the user says so ([store]), as it closes and as the app is left ([leave]). All that is
 * written goes through [writes], so that a note is opened as the store before left it. One that could not be stored stays here, with its text,
 * in [waiting], for the user to open again; the next start of the app, and each day, try it again ([recover]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NotesModel(private val notes: Notes, private val scope: CoroutineScope, private val newId: () -> String = { UUID.randomUUID().toString() }) {
    private val writes = InOrder(scope)
    private val opened = MutableStateFlow<OpenNote?>(null)
    private val left = MutableStateFlow<Map<String, OpenNote>>(emptyMap())

    /** What was asked to open last: what is read for one asked before it is not shown. */
    private val asked = AtomicLong()

    /** Null until they are read. Followed only while a screen shows them. */
    val list: StateFlow<List<Notes.Note>?> = notes.observe().stateIn<List<Notes.Note>?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    val open: StateFlow<OpenNote?> = opened.asStateFlow()

    /** Those closed with something typed that could not be stored, by their ids. */
    val waiting: StateFlow<Map<String, OpenNote>> = left.asStateFlow()

    init {
        scope.launch {
            opened.collectLatest { note -> if (note != null) watch(note) }
        }
        scope.launch {
            opened.collectLatest { note -> if (note != null) notes.observe(note.id).collect { inTurn { look(note) } } }
        }
    }

    /** Has each change of [note] written down. One that comes while the one before is written goes with the next. */
    private suspend fun watch(note: OpenNote) {
        var last: Pair<CharSequence, CharSequence>? = null
        snapshotFlow { note.title.text to note.body.text }.conflate().collect { now ->
            // A cursor moved is no change. What is typed before this begins is one.
            if (last?.let { (title, body) -> now.first.contentEquals(title) && now.second.contentEquals(body) } == true) return@collect
            if (note.told.value == OpenNote.Told.STORED && note.draft.isTyped) note.tell(null)
            last = now
            delay(DRAFT_AFTER_MS)
            inTurn { keep(note) }
        }
    }

    /** Writes the draft of the note open now, as the app may be about to go. */
    fun keep() {
        val note = opened.value ?: return
        inTurn { keep(note) }
    }

    private fun keep(note: OpenNote) {
        if (note.isMoved) return
        try {
            notes.keep(note.draft)
            if (note.told.value == OpenNote.Told.NOT_KEPT) note.tell(null)
        } catch (failure: IOException) {
            Log.w(TAG, "a draft was not written", failure)
            note.tell(OpenNote.Told.NOT_KEPT)
        }
    }

    /** A new note, unless the one open is one with no words yet. */
    fun start() {
        val now = opened.value
        if (now != null && now.began == null && now.typed.isBlank) return
        asked.incrementAndGet()
        show(OpenNote(newId(), began = null, TextFieldState(), TextFieldState()))
    }

    /** Opens the note [id] with what was typed on it and not stored, the body's cursor at [cursor] or after its text. */
    fun open(id: String, cursor: TextRange? = null) {
        val mine = asked.incrementAndGet()
        if (opened.value?.id == id) return
        inTurn {
            val note = left.value[id] ?: notes.draft(id)?.let(OpenNote::of) ?: (notes.standing(id) as? Standing.Here)?.let { OpenNote.of(id, it.text) } ?: return@inTurn
            if (asked.get() != mine) return@inTurn
            cursor?.let { to -> note.body.edit { selection = TextRange(to.start.coerceIn(0, length), to.end.coerceIn(0, length)) } }
            left.update { it - id }
            show(note)
        }
    }

    private fun show(note: OpenNote?) {
        var before: OpenNote? = null
        opened.update { now -> note.also { before = now } }
        before?.takeIf { it.id != note?.id }?.let(::finish)
    }

    /** Stores the note [closed], and once more what a key pressed as it closed put there after. */
    private fun finish(closed: OpenNote) {
        inTurn { storeOrWait(closed) }
        scope.launch {
            delay(CLOSED_AFTER_MS)
            inTurn { if (closed.draft.isTyped && closed.id !in left.value && opened.value?.id != closed.id) storeOrWait(closed) }
        }
    }

    private fun storeOrWait(note: OpenNote) {
        if (!store(note)) left.update { it + (note.id to note) }
    }

    /** Closes the note, as the back key does: what is typed is stored. */
    fun close() {
        asked.incrementAndGet()
        show(null)
    }

    /** Stores what is typed, as the user asks. */
    fun store() {
        val note = opened.value ?: return
        inTurn { if (store(note) && note.began != null && !note.draft.isTyped) note.tell(OpenNote.Told.STORED) }
    }

    /** The app or the destination is left, and the note stays open: what is typed is stored. */
    fun leave() {
        val note = opened.value ?: return
        inTurn { store(note) }
    }

    /** Whether nothing typed on [note] waits any more. */
    private fun store(note: OpenNote): Boolean {
        if (note.isMoved) return true
        keep(note)
        val outcome = try {
            notes.store(note.draft)
        } catch (failure: Exception) {
            Log.w(TAG, "a note was not stored", failure)
            if (note.told.value != OpenNote.Told.NOT_KEPT) note.tell(OpenNote.Told.NOT_STORED)
            return false
        }
        when (outcome) {
            is Outcome.Stored -> {
                note.began = outcome.text
                note.tell(null)
            }
            Outcome.Nothing -> note.tell(null)
            is Outcome.Changed -> note.tell(OpenNote.Told.CHANGED)
            Outcome.Trashed -> note.tell(OpenNote.Told.TRASHED)
            Outcome.TooLong -> note.tell(OpenNote.Told.TOO_LONG)
            Outcome.Gone -> forget(note)
        }
        return outcome is Outcome.Stored || outcome == Outcome.Nothing || outcome == Outcome.Gone
    }

    /** What the store says of [note] now, which may be what this stored itself. */
    private fun look(note: OpenNote) {
        if (note.isMoved || opened.value !== note) return
        when (val now = notes.standing(note.id)) {
            is Standing.Here -> when {
                now.text == note.began -> if (note.told.value in listOf(OpenNote.Told.CHANGED, OpenNote.Told.TRASHED)) note.tell(null)
                // Nothing is typed on it that its new words would take the place of.
                !note.draft.isTyped -> opened.compareAndSet(note, OpenNote.of(note.id, now.text))
                now.text == note.draft.wanted -> note.began = now.text
                else -> note.tell(OpenNote.Told.CHANGED)
            }
            is Standing.Trashed -> if (note.draft.isTyped) note.tell(OpenNote.Told.TRASHED) else opened.compareAndSet(note, null)
            Standing.Gone -> forget(note)
            Standing.Absent -> Unit
        }
    }

    /** Stores what is typed in the place of what another changed the note to. */
    fun overwrite() {
        val note = opened.value ?: return
        inTurn {
            (notes.standing(note.id) as? Standing.Here)?.let { note.began = it.text }
            store(note)
        }
    }

    /** Makes a note of its own of what is typed, which goes on there, and leaves the other as it was changed. */
    fun storeAsNew() {
        val note = opened.value ?: return
        inTurn {
            val draft = note.draft
            val id = try {
                notes.storeAsNew(draft)
            } catch (failure: Exception) {
                Log.w(TAG, "a note was not stored", failure)
                return@inTurn note.tell(OpenNote.Told.NOT_STORED)
            }
            note.isMoved = true
            opened.compareAndSet(note, OpenNote(id, draft.wanted, note.title, note.body))
        }
    }

    /** Stores the note open, closes it and has [throwAway] put it in the trash; one that cannot be stored stays. A new one with no words only closes. */
    fun throwAway(throwAway: (id: String, title: String) -> Unit) {
        val note = opened.value ?: return
        inTurn {
            if (!store(note)) return@inTurn
            opened.compareAndSet(note, null)
            note.began?.let { throwAway(note.id, it.title) }
        }
    }

    /** Stores what a process that died, or a full disk, left: as the app starts, and each day. */
    fun recover() = inTurn {
        for (draft in notes.drafts()) {
            if (draft.id == opened.value?.id) continue
            val note = left.value[draft.id] ?: OpenNote.of(draft)
            if (store(note)) left.update { it - draft.id } else left.update { it + (draft.id to note) }
        }
        // What is in no file either.
        for (note in left.value.values) if (store(note)) left.update { it - note.id }
    }

    /** Ends what is typed on the notes that were deleted for good, in their files too. */
    fun forgetGone() {
        notes.forgetGone()
        for (note in left.value.values + listOfNotNull(opened.value)) if (notes.standing(note.id) == Standing.Gone) forget(note)
    }

    private fun forget(note: OpenNote) {
        note.isMoved = true
        opened.compareAndSet(note, null)
        left.update { it - note.id }
    }

    /** What is open and where its cursor is; its text is in its draft or its note. Null for none. */
    fun saved(): Bundle? = opened.value?.let { note ->
        Bundle().apply {
            putString(OPEN, note.id)
            putIntArray(CURSOR, note.body.selection.run { intArrayOf(start, end) })
        }
    }

    fun restore(saved: Bundle) {
        open(saved.getString(OPEN) ?: return, saved.getIntArray(CURSOR)?.takeIf { it.size == 2 }?.let { (start, end) -> TextRange(start, end) })
    }

    /** What fails in [write] ends that alone. */
    private fun inTurn(write: () -> Unit) = writes.add {
        try {
            write()
        } catch (failure: Exception) {
            Log.w(TAG, "a note was not read or written", failure)
        }
    }

    internal companion object {
        private const val TAG = "NotesModel"

        /**
         * How long after a letter the draft is written, with all typed since. A process that is killed loses no more than this and the write
         * itself, some letters of the fastest typing. Less would write the whole of a long note, to the disk itself, for each letter.
         */
        const val DRAFT_AFTER_MS = 300L

        /** By then a key pressed as the note closed has come to its text. */
        private const val CLOSED_AFTER_MS = 500L
        private const val STOP_AFTER_MS = 5_000L
        private const val OPEN = "open"
        private const val CURSOR = "cursor"
    }
}
