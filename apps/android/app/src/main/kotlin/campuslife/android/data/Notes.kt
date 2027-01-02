package campuslife.android.data

import android.util.Log
import campuslife.wire.EntityName
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.Patch
import campuslife.wire.SetEntry
import campuslife.wire.wireJson
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The words of a note: as they are typed, and [asStored] as a row has them. */
data class NoteText(val title: String = "", val body: String = "") {
    val isBlank: Boolean get() = title.isBlank() && body.isBlank()

    /**
     * These as they are stored: lines end in a line feed and all is NFC (E7), a body of spaces is none, and the title is one line. A note
     * has a title, so one with none typed is called by the first line of its body, or else stays [called].
     */
    fun asStored(called: String = ""): NoteText {
        val lines = if (body.isBlank()) "" else nfc(body.replace("\r\n", "\n").replace('\r', '\n'))
        val typed = nfc(title.replace(LINE_ENDS, " ").trim())
        return NoteText(typed.ifEmpty { nameOf(lines) }.ifEmpty { called }, lines)
    }

    /** These, of a row, as they are typed on: a title that is only what the note is called by its body is not one to type on. */
    fun shown(): NoteText = if (title == nameOf(body)) copy(title = "") else this

    companion object {
        /** What a note with no title typed is called: the first line of [body] with words, without the marks of a Markdown heading. */
        fun nameOf(body: CharSequence): String {
            val line = body.lineSequence().firstOrNull { it.isNotBlank() } ?: return ""
            return beginningOf(line.trim().replace(HEADING, ""), NAME_CHARS).trim()
        }

        private val LINE_ENDS = Regex("[\\r\\n]+")
        private val HEADING = Regex("^#{1,6}\\s+")
        private const val NAME_CHARS = 80
    }
}

/**
 * What is typed on the note [id] and not stored: [typed], as it was typed, over the words [began] the note had as the typing began, null for a
 * note that is not stored yet. That one is made with [fields], which are those of the note it was typed on first. [asNew] is the id of the note
 * the user had this stored as instead, from then until that one has a draft of its own.
 */
data class NoteDraft(val id: String, val typed: NoteText, val began: NoteText?, val fields: JsonObject = NO_FIELDS, val asNew: String? = null) {
    private val shown: NoteText get() = began?.shown() ?: NoteText()

    /** What storing it makes of the note: what was not typed on is as it was. */
    val wanted: NoteText
        get() {
            val stored = typed.asStored(called = began?.title.orEmpty())
            return NoteText(
                if (began != null && typed.title == shown.title && shown.title.isNotEmpty()) began.title else stored.title,
                if (began != null && typed.body == shown.body) began.body else stored.body,
            )
        }

    /** Whether there is anything to store: a new note with no words is none. */
    val isTyped: Boolean get() = if (began == null) !typed.isBlank else typed != shown && wanted != began

    /** No row takes a text of this length. */
    val isTooLong: Boolean get() = wanted.let { isTooLong(it.title) || isTooLong(it.body) }

    internal companion object {
        val NO_FIELDS = JsonObject(emptyMap())
    }
}

/**
 * The user's notes, `note` Items, and the drafts of what is typed on them, one file each in [folder] (D62). All there is of a draft is
 * here, so what outlives what is decided once: a draft is written before its note is stored and deleted after, and a note deleted for good
 * takes its draft along.
 */
class Notes(private val owner: OwnerDevice, private val folder: File, private val newId: () -> String = { UUID.randomUUID().toString() }) {
    private val db = owner.db

    /** A note as its list shows it. */
    data class Note(val id: String, val text: NoteText, val rev: Long)

    /** How a note stands in the store. */
    sealed interface Standing {
        data class Here(val text: NoteText) : Standing

        data class Trashed(val text: NoteText) : Standing

        /** It was deleted for good. */
        data object Gone : Standing

        /** It was never stored, or its row was lost. */
        data object Absent : Standing
    }

    /** How storing a draft ended. */
    sealed interface Outcome {
        /** The note says [text] now, which is what the draft says, written by this or there already. */
        data class Stored(val text: NoteText) : Outcome

        /** Nothing is typed, and nothing was written. */
        data object Nothing : Outcome

        /** Nothing is typed, and the note says [now], which is not what the draft began with. */
        data class Newer(val now: NoteText) : Outcome

        /** The note says [now], which is neither what the draft began with nor what it says: nothing was written. */
        data class Changed(val now: NoteText) : Outcome

        data object Trashed : Outcome

        data object Gone : Outcome

        data object TooLong : Outcome
    }

    /** The notes, the last written first. */
    fun observe(): Flow<List<Note>> = db.cache().observeItems().map { rows ->
        rows.map { wireJson.parseToJsonElement(it.json).jsonObject }.filter { it.text("kind") == ItemKind.NOTE.value && it[DELETED_AT].isNone() }
            .map { Note(it.text("id")!!, textOf(it), (it["rev"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0) }
            .sortedWith(compareByDescending(Note::rev).thenBy(Note::id))
    }.distinctUntilChanged()

    fun observe(id: String): Flow<Standing> = db.cache().observeItem(id).map { standing(id) }.distinctUntilChanged()

    fun standing(id: String): Standing {
        val row = rowOf(id)
        return when {
            row == null -> if (isGone(id)) Standing.Gone else Standing.Absent
            !row[DELETED_AT].isNone() -> Standing.Trashed(textOf(row))
            else -> Standing.Here(textOf(row))
        }
    }

    private fun rowOf(id: String): JsonObject? = db.cache().get(ITEM, id)?.let { wireJson.parseToJsonElement(it.data).jsonObject }

    private fun isGone(id: String): Boolean = db.owner().tombstone(ITEM, id) != null

    /** What was typed on the note [id] and is not stored. One that cannot be read is put aside, where nothing typed on takes its place. */
    @Synchronized
    fun draft(id: String): NoteDraft? = read(file(id))?.let { if (it.asNew == null) it else null.also { _ -> asNew(it) } }

    /** Every draft there is. One put aside that can be read again, as by a later build, is back first. */
    @Synchronized
    fun drafts(): List<NoteDraft> {
        for (aside in files().filter { ASIDE in it.name }) {
            val draft = file(aside.name.substringBefore('.'))
            if (!draft.exists() && canRead(aside)) aside.renameTo(draft)
        }
        return files().filter { it.name.endsWith(ENDING) }.mapNotNull(::readOrLeave).mapNotNull { if (it.asNew == null) it else asNew(it) }.distinctBy(NoteDraft::id)
    }

    private fun files(): List<File> = folder.listFiles().orEmpty().toList()

    /**
     * Writes [draft] down, in the place of the one before, or ends that when nothing is typed. None is written of a note that is gone for good.
     *
     * @throws IOException when it could not be written, as on a full disk; the one before is there still.
     */
    @Synchronized
    fun keep(draft: NoteDraft) {
        if (!draft.isTyped || isGone(draft.id)) return drop(draft.id)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("$folder cannot be made")
        try {
            writeWhole(file(draft.id), written(draft))
        } catch (failure: IllegalStateException) {
            throw IOException(failure)
        } finally {
            part(draft.id).delete()
        }
    }

    /**
     * Stores [draft] as its note and ends it; with [over], in the place of that too, if the note was changed to it. Its words are in the file
     * before they are in the row, so what dies between the two, or before the file is deleted, is told by the next to store it: the row has them
     * already. Where the file cannot be written the row still may.
     */
    @Synchronized
    fun store(draft: NoteDraft, over: NoteText? = null): Outcome {
        try {
            keep(draft)
        } catch (full: IOException) {
            Log.w(TAG, "the draft ${draft.id} was not written; its note may be", full)
        }
        val outcome = owner.write { put(draft, over) }
        if (outcome is Outcome.Stored || outcome is Outcome.Newer || outcome == Outcome.Nothing || outcome == Outcome.Gone) drop(draft.id)
        return outcome
    }

    private fun OwnerDevice.Writing.put(draft: NoteDraft, over: NoteText?): Outcome {
        val wanted = draft.wanted
        val now = when (val standing = standing(draft.id)) {
            is Standing.Here -> standing.text
            is Standing.Trashed -> return if (!draft.isTyped) Outcome.Nothing else if (standing.text == wanted) Outcome.Stored(wanted) else Outcome.Trashed
            Standing.Gone -> return Outcome.Gone
            Standing.Absent -> null
        }
        return when {
            !draft.isTyped -> if (now == null || now == draft.began) Outcome.Nothing else Outcome.Newer(now)
            now == wanted -> Outcome.Stored(wanted)
            draft.isTooLong -> Outcome.TooLong
            now == null -> Outcome.Stored(wanted).also { createItem(ItemData(ItemKind.NOTE, wanted.title, body = wanted.body.ifEmpty { null }, fields = draft.fields), draft.id) }
            now != draft.began && now != over -> Outcome.Changed(now)
            else -> Outcome.Stored(wanted).also { change(draft.id, now, wanted) }
        }
    }

    /** Sets what [wanted] has otherwise than the note [id] has [now], and no other key: what the note cites and is tied to stays. */
    private fun OwnerDevice.Writing.change(id: String, now: NoteText, wanted: NoteText) {
        val row = checkNotNull(rowOf(id))
        fun entry(key: String, to: String) =
            SetEntry(OwnWrites.seenOf(MutableEntity.ITEM, key, row[key] ?: JsonNull), if (to.isEmpty()) JsonNull else JsonPrimitive(to))
        val set = buildMap {
            if (wanted.title != now.title) put(TITLE, entry(TITLE, wanted.title))
            if (wanted.body != now.body) put(BODY, entry(BODY, wanted.body))
        }
        val answer = apply(Patch(UUID.randomUUID().toString(), MutableEntity.ITEM, id, set))
        check(answer.result == MutationOutcome.APPLIED) { "a note was changed over what it says, and the owner answered ${answer.result}" }
    }

    /**
     * Has what is typed in [draft] be a note of its own, with what the one it was typed on cites, so that its marks still say what they did: its
     * draft is there once this returns it, and [store] makes the note. Which note that is stands in the draft before anything else is done, so
     * wherever this dies the next to read it goes on to the same one. Null when the note it was typed on is gone for good, and the words with it.
     *
     * @throws IOException when it could not be written; [draft] is there still.
     */
    @Synchronized
    fun asNew(draft: NoteDraft): NoteDraft? {
        val id = draft.asNew ?: newId().also { keep(draft.copy(asNew = it)) }
        // It came so far before, and may have been typed on since.
        val isThere = draft.asNew != null && (file(id).exists() || standing(id) != Standing.Absent)
        val new = if (isThere) read(file(id)) else NoteDraft(id, draft.typed, began = null, rowOf(draft.id)?.get(FIELDS) as? JsonObject ?: NoteDraft.NO_FIELDS)
        if (isGone(draft.id)) return null.also { drop(draft.id) }
        if (!isThere) {
            try {
                keep(new!!)
            } catch (failure: IOException) {
                // It may be there all the same, and the next press makes another.
                throw failure.also { drop(id) }
            }
        }
        drop(draft.id)
        return new
    }

    /** Ends the drafts of the notes that were deleted for good; the words of them go with the note. */
    @Synchronized
    fun forgetGone() {
        for (file in files()) if (isGone(file.name.substringBefore('.'))) file.delete()
    }

    private fun drop(id: String) {
        for (file in listOf(file(id), part(id))) if (file.exists() && !file.delete()) Log.w(TAG, "the draft $id was not deleted; the next start tries again")
    }

    private fun read(file: File): NoteDraft? = try {
        draftOf(file)
    } catch (_: FileNotFoundException) {
        null
    } catch (failure: IOException) {
        putAside(file, failure)
    } catch (failure: IllegalArgumentException) {
        putAside(file, failure)
    }

    /** As [read]: one that cannot be put aside either keeps no other from being read. */
    private fun readOrLeave(file: File): NoteDraft? = try {
        read(file)
    } catch (failure: IOException) {
        null.also { Log.w(TAG, "a draft was left as it is", failure) }
    }

    private fun canRead(file: File): Boolean = try {
        draftOf(file)
        true
    } catch (_: IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    /** What [file] has, whose name begins with the note's id. */
    private fun draftOf(file: File): NoteDraft {
        val kept = Json.parseToJsonElement(file.readText()).jsonObject
        return NoteDraft(
            file.name.substringBefore('.'), textOf(kept), (kept[BEGAN] as? JsonObject)?.let(::textOf), kept[FIELDS] as? JsonObject ?: NoteDraft.NO_FIELDS, kept.text(AS_NEW),
        )
    }

    private fun written(draft: NoteDraft): String = buildJsonObject {
        put(TITLE, draft.typed.title)
        put(BODY, draft.typed.body)
        draft.began?.let { began ->
            putJsonObject(BEGAN) {
                put(TITLE, began.title)
                put(BODY, began.body)
            }
        }
        if (draft.fields.isNotEmpty()) put(FIELDS, draft.fields)
        draft.asNew?.let { put(AS_NEW, it) }
    }.toString()

    /** Only the kind of [failure] is logged: what a parser says can hold what it read. */
    private fun putAside(file: File, failure: Exception): NoteDraft? {
        val aside = generateSequence(1) { it + 1 }.map { File(folder, "${file.name.removeSuffix(ENDING)}$ASIDE$it") }.first { !it.exists() }
        Log.w(TAG, "a draft cannot be read and is put aside as ${aside.name}: ${failure.javaClass.simpleName}")
        if (!file.renameTo(aside)) throw IOException("$file cannot be put aside", failure)
        return null
    }

    private fun file(id: String) = File(folder, "$id$ENDING")

    /** What [writeWhole] leaves of one it could not finish. */
    private fun part(id: String) = File(folder, "$id$ENDING.partial")

    private fun textOf(row: JsonObject) = NoteText(row.text(TITLE).orEmpty(), row.text(BODY).orEmpty())

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonElement?.isNone(): Boolean = this == null || this is JsonNull

    private companion object {
        const val TAG = "Notes"
        const val TITLE = "title"
        const val BODY = "body"
        const val BEGAN = "began"
        const val DELETED_AT = "deleted_at"
        const val FIELDS = "fields"
        const val AS_NEW = "as_new"
        const val ENDING = ".json"
        const val ASIDE = ".aside-"
        val ITEM: String = EntityName.ITEM.value
    }
}
