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
 * note that is not stored yet.
 */
data class NoteDraft(val id: String, val typed: NoteText, val began: NoteText?) {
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
}

/**
 * The user's notes, `note` Items, and the drafts of what is typed on them, one file each in [folder] (D62). All there is of a draft is
 * here, so what outlives what is decided once: a draft is written before its note is stored and deleted after, and a note deleted for good
 * takes its draft along.
 */
class Notes(private val owner: OwnerDevice, private val folder: File) {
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
        /** The note says [text] now, written by this or there already. */
        data class Stored(val text: NoteText) : Outcome

        /** A new note with no words: nothing was made. */
        data object Nothing : Outcome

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

    /** What was typed on the note [id] and is not stored. */
    fun draft(id: String): NoteDraft? = read(file(id))

    /** Every draft there is. One that cannot be read stays as it is, for a later build. */
    fun drafts(): List<NoteDraft> = folder.listFiles().orEmpty().filter { it.name.endsWith(ENDING) }.mapNotNull(::read)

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
     * Stores [draft] as its note and ends it. Its words are in the file before they are in the row, so what dies between the two, or before the
     * file is deleted, is told by the next to store it: the row has them already. Where the file cannot be written the row still may.
     */
    @Synchronized
    fun store(draft: NoteDraft): Outcome {
        try {
            keep(draft)
        } catch (full: IOException) {
            Log.w(TAG, "the draft ${draft.id} was not written; its note may be", full)
        }
        val outcome = owner.write { put(draft) }
        if (outcome is Outcome.Stored || outcome == Outcome.Nothing || outcome == Outcome.Gone) drop(draft.id)
        return outcome
    }

    private fun OwnerDevice.Writing.put(draft: NoteDraft): Outcome {
        val wanted = draft.wanted
        val now = when (val standing = standing(draft.id)) {
            is Standing.Here -> standing.text
            is Standing.Trashed -> return if (draft.isTyped && standing.text != wanted) Outcome.Trashed else Outcome.Nothing
            Standing.Gone -> return Outcome.Gone
            Standing.Absent -> null
        }
        return when {
            !draft.isTyped -> if (now == null) Outcome.Nothing else Outcome.Stored(now)
            now == wanted -> Outcome.Stored(wanted)
            isTooLong(wanted.title) || isTooLong(wanted.body) -> Outcome.TooLong
            now == null -> Outcome.Stored(wanted).also { createItem(noteOf(wanted, NO_FIELDS), draft.id) }
            now != draft.began -> Outcome.Changed(now)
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

    private fun noteOf(text: NoteText, fields: JsonObject) = ItemData(ItemKind.NOTE, text.title, body = text.body.ifEmpty { null }, fields = fields)

    /**
     * Makes another note of what is typed in [draft], with what the one it was typed on cites, so that its marks still say what they did. Ends the
     * draft. Returns the new note's id.
     */
    @Synchronized
    fun storeAsNew(draft: NoteDraft): String {
        val id = owner.write {
            createItem(noteOf(draft.wanted, rowOf(draft.id)?.get("fields") as? JsonObject ?: NO_FIELDS))
        }
        drop(draft.id)
        return id
    }

    /** Ends the drafts of the notes that were deleted for good; the words of them go with the note. */
    @Synchronized
    fun forgetGone() {
        for (file in folder.listFiles().orEmpty()) if (isGone(file.name.substringBefore('.'))) file.delete()
    }

    /** Ends every draft: what is restored from a backup takes the place of all there is (#312). */
    @Synchronized
    fun dropAll() {
        for (file in folder.listFiles().orEmpty()) file.delete()
    }

    private fun drop(id: String) {
        for (file in listOf(file(id), part(id))) if (file.exists() && !file.delete()) Log.w(TAG, "the draft $id was not deleted; the next start tries again")
    }

    private fun read(file: File): NoteDraft? = try {
        val kept = Json.parseToJsonElement(file.readText()).jsonObject
        NoteDraft(file.name.removeSuffix(ENDING), textOf(kept), (kept[BEGAN] as? JsonObject)?.let(::textOf))
    } catch (_: FileNotFoundException) {
        null
    } catch (failure: IOException) {
        unreadable(file, failure)
    } catch (failure: IllegalArgumentException) {
        unreadable(file, failure)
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
    }.toString()

    /** The kind of [failure] alone: what a parser says can hold what it read. */
    private fun unreadable(file: File, failure: Exception): NoteDraft? =
        null.also { Log.w(TAG, "the draft ${file.name} cannot be read: ${failure.javaClass.simpleName}") }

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
        const val ENDING = ".json"
        val NO_FIELDS = JsonObject(emptyMap())
        val ITEM: String = EntityName.ITEM.value
    }
}
