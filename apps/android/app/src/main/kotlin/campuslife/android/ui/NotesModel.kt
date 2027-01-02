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
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.serialization.json.JsonObject

/**
 * A note as it is written: [title] and [body] are the fields themselves, which are here and not on the screen, so that the cursor, what an
 * undo takes back and a syllable half composed are as they were after a fold, a store or another screen. Nothing sets them while it is open.
 *
 * What the fields hold and what they [began] from change together or not at all: a note that says something else now is another [OpenNote],
 * and one that says what is typed here [stands].
 */
class OpenNote internal constructor(val id: String, began: NoteText?, val title: TextFieldState, val body: TextFieldState, private val fields: JsonObject = NoteDraft.NO_FIELDS) {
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

    private val telling = MutableStateFlow<Told?>(null)
    private val asking = MutableStateFlow<Told?>(null)
    private val shown = MutableStateFlow<Told?>(null)

    /** What to say first: how the last writing went, or else what is [asked]. */
    val told: StateFlow<Told?> = shown.asStateFlow()

    /** What the user has to decide, [Told.CHANGED] or [Told.TRASHED], for as long as it is so, whatever else is told meanwhile. */
    val asked: StateFlow<Told?> = asking.asStateFlow()

    /** The words the note has in the store, which it is typed over; null while it has none. */
    @Volatile
    internal var began: NoteText? = began
        private set

    /** Another note has what is typed here, and this is stored no more. */
    @Volatile
    internal var isMoved = false

    /** The field that has the focus, and has it again as the screen is made again: at first the text of a new note. */
    internal var writing: TextFieldState? = body.takeIf { began == null }

    /** A screen has shown it, and the focus is the user's since. */
    internal var isShown = false

    internal val typed: NoteText get() = NoteText(wellFormed(title.text), wellFormed(body.text))

    internal val draft: NoteDraft get() = NoteDraft(id, typed, began, fields)

    /** What the list calls it while it is no note of the store. */
    val name: String get() = draft.wanted.title

    /** What the note says that the user was asked about, under [Told.CHANGED]. */
    @Volatile
    internal var askedAbout: NoteText? = null
        private set

    /** The note says [text], which is what was typed here. */
    internal fun stands(text: NoteText) {
        began = text
    }

    @Synchronized
    internal fun tell(what: Told?) {
        telling.value = what
        shown.value = what ?: asking.value
    }

    @Synchronized
    internal fun ask(what: Told?, about: NoteText? = null) {
        askedAbout = about
        asking.value = what
        tell(telling.value.takeUnless { it == Told.STORED && what != null })
    }

    /** This with the words [now], the cursor and the focus where they were. */
    internal fun with(now: NoteText): OpenNote = of(id, now).also { new ->
        new.body.edit { selection = TextRange(minOf(this@OpenNote.body.selection.end, length)) }
        new.writing = if (writing === title) new.title else if (writing === body) new.body else null
        new.isShown = isShown
    }

    internal companion object {
        fun of(draft: NoteDraft) = OpenNote(draft.id, draft.began, TextFieldState(draft.typed.title), TextFieldState(draft.typed.body), draft.fields)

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
class NotesModel(
    private val notes: Notes,
    private val scope: CoroutineScope,
    /** What the Capture a note was made of says beyond its body, as of any Item ([AgendaModel.beyondBody]). */
    val beyondBody: (itemId: String) -> String? = { null },
) {
    private val writes = InOrder(scope)
    private val opened = MutableStateFlow<OpenNote?>(null)
    private val left = MutableStateFlow<Map<String, OpenNote>>(emptyMap())

    private class Asked(val id: String)

    /** What was asked to open last and is not open yet: what is read for one asked before it is not shown. */
    private val asked = AtomicReference<Asked?>()

    /** Null until they are read. Followed only while a screen shows them. */
    val list: StateFlow<List<Notes.Note>?> = notes.observe().stateIn<List<Notes.Note>?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    val open: StateFlow<OpenNote?> = opened.asStateFlow()

    /** The note that is open, or is about to be. */
    val openId: String? get() = asked.get()?.id ?: opened.value?.id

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
            inTurn {
                keep(note)
                // What is typed may be what the note says, or nothing any more.
                look(note)
            }
        }
    }

    /** Writes the draft of the note open now, as the app may be about to go. */
    fun keep() {
        val note = opened.value ?: return
        inTurn { keep(note) }
    }

    /** Whether what is typed is in its file, where there is anything to keep. */
    private fun keep(note: OpenNote): Boolean {
        if (note.isMoved) return true
        try {
            notes.keep(note.draft)
        } catch (failure: IOException) {
            Log.w(TAG, "a draft was not written", failure)
            note.tell(OpenNote.Told.NOT_KEPT)
            return false
        }
        val said = note.told.value
        if (said == OpenNote.Told.NOT_KEPT || (said == OpenNote.Told.TOO_LONG && !note.draft.isTooLong)) note.tell(null)
        return true
    }

    /** A new note, unless the one open is one with no words yet. */
    fun start() {
        val now = opened.value
        if (now != null && now.began == null && now.typed.isBlank) return
        asked.set(null)
        show(OpenNote(UUID.randomUUID().toString(), began = null, TextFieldState(), TextFieldState()))
    }

    /** Opens the note [id] with what was typed on it and not stored, the body's cursor at [cursor] or after its text. Where there is no such note none is open. */
    fun open(id: String, cursor: TextRange? = null) {
        val mine = Asked(id).takeIf { opened.value?.id != id }
        asked.set(mine)
        if (mine == null) return
        inTurn {
            try {
                val note = left.value[id] ?: notes.draft(id)?.let(OpenNote::of) ?: (notes.standing(id) as? Standing.Here)?.let { OpenNote.of(id, it.text) }
                if (asked.get() !== mine) return@inTurn
                cursor?.let { to -> note?.body?.edit { selection = TextRange(to.start.coerceIn(0, length), to.end.coerceIn(0, length)) } }
                left.update { it - id }
                show(note)
            } finally {
                asked.compareAndSet(mine, null)
            }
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
        asked.set(null)
        show(null)
    }

    /** Stores what is typed, as the user asks. */
    fun store() {
        val note = opened.value ?: return
        inTurn { if (store(note) && opened.value === note && note.began != null && !note.draft.isTyped) note.tell(OpenNote.Told.STORED) }
    }

    /** The app or the destination is left, and the note stays open: what is typed is stored. */
    fun leave() {
        val note = opened.value ?: return
        inTurn { store(note) }
    }

    /** Whether nothing typed on [note] waits any more. It takes the place of [over] too, if the note says that. */
    private fun store(note: OpenNote, over: NoteText? = null): Boolean {
        if (note.isMoved) return true
        var isKept = false
        val outcome = try {
            isKept = keep(note)
            notes.store(note.draft, over)
        } catch (failure: Exception) {
            Log.w(TAG, "a note was not stored", failure)
            note.tell(if (isKept) OpenNote.Told.NOT_STORED else OpenNote.Told.NOT_KEPT)
            return false
        }
        when (outcome) {
            is Outcome.Stored -> note.stands(outcome.text)
            is Outcome.Newer -> renew(note, outcome.now)
            Outcome.Gone -> forget(note)
            else -> Unit
        }
        val isDone = outcome is Outcome.Stored || outcome is Outcome.Newer || outcome == Outcome.Nothing || outcome == Outcome.Gone
        when (outcome) {
            is Outcome.Changed -> note.ask(OpenNote.Told.CHANGED, outcome.now)
            Outcome.Trashed -> note.ask(OpenNote.Told.TRASHED)
            else -> note.ask(null)
        }
        if (outcome == Outcome.TooLong) note.tell(OpenNote.Told.TOO_LONG) else if (isDone || isKept) note.tell(null)
        return isDone
    }

    /** What the store says of the note open now, and what that is to what is typed. */
    private fun look(note: OpenNote) {
        if (note.isMoved || opened.value !== note) return
        val draft = note.draft
        when (val now = notes.standing(note.id)) {
            is Standing.Here -> when {
                now.text == note.began || (draft.isTyped && now.text == draft.wanted) -> {
                    note.stands(now.text)
                    note.ask(null)
                    // Its draft may be there still.
                    keep(note)
                }
                !draft.isTyped -> renew(note, now.text)
                else -> note.ask(OpenNote.Told.CHANGED, now.text)
            }
            is Standing.Trashed -> if (draft.isTyped) note.ask(OpenNote.Told.TRASHED) else opened.compareAndSet(note, null)
            Standing.Gone -> forget(note)
            Standing.Absent -> note.ask(null)
        }
    }

    /** Shows [now], which the note says, in the place of [note], on which nothing is typed. */
    private fun renew(note: OpenNote, now: NoteText) {
        val new = note.with(now)
        if (!opened.compareAndSet(note, new)) return
        // A key may have been pressed just before the other was on the screen: what it typed is a change to ask about.
        scope.launch {
            delay(CLOSED_AFTER_MS)
            inTurn {
                if (!note.draft.isTyped || new.draft.isTyped) return@inTurn
                if (opened.compareAndSet(new, note)) look(note) else if (opened.value?.id != note.id) storeOrWait(note)
            }
        }
    }

    /** Stores what is typed in the place of what another changed the note to, which is asked about again if it was changed once more since. */
    fun overwrite() {
        val note = opened.value ?: return
        val over = note.askedAbout
        inTurn { store(note, over) }
    }

    /** Makes a note of its own of what is typed, which goes on there, and leaves the other as it was changed. */
    fun storeAsNew() {
        val note = opened.value ?: return
        inTurn {
            if (note.isMoved || !note.draft.isTyped) return@inTurn
            if (note.draft.isTooLong) return@inTurn note.tell(OpenNote.Told.TOO_LONG)
            var isKept = false
            val draft = try {
                isKept = keep(note)
                notes.asNew(note.draft)
            } catch (failure: Exception) {
                Log.w(TAG, "a note was not made of what is typed on another", failure)
                return@inTurn note.tell(if (isKept) OpenNote.Told.NOT_STORED else OpenNote.Told.NOT_KEPT)
            } ?: return@inTurn forget(note)
            note.isMoved = true
            val new = OpenNote(draft.id, began = null, note.title, note.body, draft.fields)
            new.writing = note.writing
            new.isShown = note.isShown
            if (opened.compareAndSet(note, new)) store(new) else finish(new)
        }
    }

    /** Stores the note open, closes it and has [throwAway] put it in the trash; one that cannot be stored stays. A new one with no words only closes. */
    fun throwAway(throwAway: (id: String, title: String) -> Unit) {
        val note = opened.value ?: return
        inTurn {
            if (!store(note) || note.isMoved) return@inTurn
            // The store may have shown what the note says now in its place.
            val now = opened.value?.takeIf { it.id == note.id } ?: note
            opened.compareAndSet(now, null)
            now.began?.let { throwAway(now.id, it.title) }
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

/** [text] as it can be written down: half of a letter outside the first 65,536, as a cut paste leaves, is the sign for one unknown. */
private fun wellFormed(text: CharSequence): String {
    fun isHalf(at: Int) = text[at].isSurrogate() &&
        !(text[at].isHighSurrogate() && at + 1 < text.length && text[at + 1].isLowSurrogate()) &&
        !(text[at].isLowSurrogate() && at > 0 && text[at - 1].isHighSurrogate())
    if (text.indices.none(::isHalf)) return text.toString()
    return String(CharArray(text.length) { if (isHalf(it)) '\uFFFD' else text[it] })
}
