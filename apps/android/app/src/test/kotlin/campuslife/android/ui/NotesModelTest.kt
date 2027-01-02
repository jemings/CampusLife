package campuslife.android.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.EntityRef
import campuslife.android.data.NoteDraft
import campuslife.android.data.NoteText
import campuslife.android.data.Notes
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.emptyFolder
import campuslife.android.data.memoryDatabase
import campuslife.android.data.ownerOf
import campuslife.android.ui.OpenNote.Told
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

/** "노트" as it is typed in, left and killed: no word is lost, and no note is made or written that the user did not write. */
@OptIn(ExperimentalFoundationApi::class)
@RunWith(AndroidJUnit4::class)
class NotesModelTest {
    private val store = ModelStore(memoryDatabase())
    private val owner = ownerOf(store.db)
    private val items = UserData(owner)
    private val folder = emptyFolder()
    private val notes = Notes(owner, folder)
    private var model = NotesModel(notes, store.scope(Dispatchers.IO))

    @After
    fun close() = store.close()

    private val note get() = model.open.value!!

    private fun until(holds: () -> Boolean) = runBlocking { withTimeout(10_000) { while (!holds()) delay(10) } }

    /** What the user types in a field, which the app has told of as Compose does. */
    private fun TextFieldState.write(text: String) {
        edit { append(text) }
        Snapshot.sendApplyNotifications()
    }

    private fun listed() = runBlocking { notes.observe().first() }.map { it.text }

    private fun made(title: String, body: String? = null) = items.create(ItemData(ItemKind.NOTE, title, body = body, fields = JsonObject(emptyMap())))

    private fun trash(id: String) = items.delete(EntityRef(MutableEntity.ITEM, id))

    private fun opened(id: String): OpenNote {
        model.open(id)
        until { model.open.value?.id == id }
        return note
    }

    /** What another part of the app makes of the note [id]. */
    private fun elsewhere(id: String, body: String, title: String = "") {
        val now = (notes.standing(id) as Notes.Standing.Here).text
        notes.store(NoteDraft(id, NoteText(title, body), now))
    }

    /** The process is killed with no word to it, and the next one begins. */
    private fun killed() {
        model = NotesModel(Notes(owner, folder), store.scope(Dispatchers.IO))
    }

    /** Has no draft be written. */
    private fun block(id: String) = check(File(folder, "$id.json.partial/가득").mkdirs())

    @Test
    fun `what is typed is in its draft without the user doing anything, and there again after the process is killed`() {
        model.start()
        note.body.write("힙")
        until { notes.draft(note.id)?.typed?.body == "힙" }
        note.body.write("의 조건")
        note.title.write("3주차")
        val id = note.id
        until { notes.draft(id)?.typed == NoteText("3주차", "힙의 조건") }
        assertEquals("typing stores nothing", 0, store.db.applied().size)

        killed()
        model.recover()

        until { listed() == listOf(NoteText("3주차", "힙의 조건")) && notes.drafts().isEmpty() }
        assertEquals(NoteText("3주차", "힙의 조건"), opened(id).typed)
    }

    /** The most a killed process loses. */
    @Test
    fun `a letter waits for no other to be written down`() {
        model.start()
        val begun = System.nanoTime()
        var at = 0
        while (notes.draft(note.id) == null) {
            note.body.write("${at++}")
            Thread.sleep(20)
            check(System.nanoTime() - begun < 5_000_000_000) { "typing on keeps the draft from being written" }
        }
    }

    @Test
    fun `a new note is stored as it closes, as the user says and as the app is left, each time the one note`() {
        model.start()
        note.body.write("힙")
        model.store()
        until { note.told.value == Told.STORED }
        note.body.write("의")
        model.leave()
        until { store.db.applied().size == 2 }
        note.body.write(" 조건")
        model.close()
        until { listed() == listOf(NoteText("힙의 조건", "힙의 조건")) && notes.drafts().isEmpty() }

        assertNull(model.open.value)
        assertEquals(3, store.db.applied().size)
        assertEquals(emptyMap<String, OpenNote>(), model.waiting.value)
    }

    @Test
    fun `nothing is written of a note only read, nor of a new one with no words`() {
        val id = made("힙", "조건")
        opened(id)
        model.store()
        model.leave()
        model.close()
        model.start()
        val blank = note
        model.start()
        assertSame("the one with no words is the new one", blank, note)
        note.body.write(" \n")
        model.leave()
        model.close()
        opened(id)

        assertEquals(1, store.db.applied().size)
        assertEquals(emptyList<NoteDraft>(), notes.drafts())
    }

    /** The word composed, the cursor and what can be undone are the field's own. */
    @Test
    fun `a store leaves the field as it is`() {
        model.start()
        note.body.write("힙의 조건")
        note.body.edit { selection = TextRange(1, 3) }
        val (before, field) = note.body.text to note.body

        model.store()
        until { note.told.value == Told.STORED }

        assertSame(field, note.body)
        assertSame(before, note.body.text)
        note.body.undoState.undo()
        assertEquals("", note.body.text.toString())
        note.body.undoState.redo()
        assertEquals("힙의 조건", note.body.text.toString())
        Snapshot.sendApplyNotifications()
        note.body.write("!")
        until { note.told.value == null }
    }

    /** The draft is written some time after a letter, and what it finds then may be stored already. */
    @Test
    fun `a note said to be stored is said so until more is typed`() {
        model.start()
        // The first store of a process is slow, and this is about one that ends before the draft is due.
        note.body.write("힙")
        model.store()
        until { note.told.value == Told.STORED }
        note.body.write("의 ")
        until { note.told.value == null }
        note.body.write("조건")
        model.store()
        until { note.told.value == Told.STORED }

        Thread.sleep(2 * NotesModel.DRAFT_AFTER_MS)

        assertEquals(Told.STORED, note.told.value)
    }

    @Test
    fun `another note opened stores the one before`() {
        val (first, second) = made("하나", "1") to made("둘", "2")
        opened(first).body.write(" 더")
        opened(second)

        until { NoteText("하나", "1 더") in listed() }
        assertEquals("1 더", opened(first).typed.body)
        // The worker is at the first of these until all are asked for.
        synchronized(notes) {
            model.keep()
            model.open(second)
            model.start()
        }
        note.body.write("셋")
        model.store()
        until { note.told.value == Told.STORED }
        assertEquals("what was asked for last is open", "셋", note.typed.body)
    }

    /** A key may come between the close and the next frame. */
    @Test
    fun `a letter that comes as the note closes is stored too`() {
        model.start()
        val closing = note
        closing.body.write("힙의 조")
        model.close()
        until { listed().singleOrNull()?.body == "힙의 조" }
        closing.body.write("건")

        until { listed().singleOrNull()?.body == "힙의 조건" }
        assertEquals(2, store.db.applied().size)
    }

    @Test
    fun `with no room on the disk the text stays on the screen and the user is told, and it is stored once there is some`() {
        model.start()
        note.body.write("힙")
        until { notes.draft(note.id) != null }
        store.fillDisk()
        model.store()
        until { note.told.value == Told.NOT_STORED }
        val id = note.id
        folder.resolve("$id.json").delete()
        block(id)
        note.body.write("의 조건")
        until { note.told.value == Told.NOT_KEPT }

        model.close()
        until { id in model.waiting.value }
        assertEquals("힙의 조건", model.waiting.value.getValue(id).typed.body)
        val again = opened(id)
        assertEquals("힙의 조건", again.typed.body)
        assertEquals(Told.NOT_KEPT, again.told.value)
        assertEquals(emptyMap<String, OpenNote>(), model.waiting.value)
        model.close()
        until { id in model.waiting.value }
        store.freeDisk()
        model.recover()

        until { model.waiting.value.isEmpty() }
        assertEquals(listOf(NoteText("힙의 조건", "힙의 조건")), listed())
    }

    @Test
    fun `a note changed under what is typed is not written over until the user says so`() {
        val id = made("힙", "처음")
        opened(id).body.write(" 내 글")
        until { notes.draft(id) != null }
        elsewhere(id, "다른 글")
        until { note.told.value == Told.CHANGED }
        model.store()
        model.close()
        until { id in model.waiting.value }
        assertEquals(listOf("다른 글"), listed().map { it.body })

        killed()
        model.recover()
        until { id in model.waiting.value }
        assertEquals("처음 내 글", opened(id).typed.body)
        assertEquals(Told.CHANGED, note.told.value)
        model.overwrite()

        until { note.told.value == null }
        assertEquals(listOf("처음 내 글"), listed().map { it.body })
    }

    @Test
    fun `what is typed over a changed note goes on as a note of its own`() {
        val id = made("힙", "처음")
        val field = opened(id).body
        field.write(" 내 글")
        elsewhere(id, "다른 글")
        until { note.told.value == Told.CHANGED }

        // The app is left before the other is made.
        synchronized(notes) {
            model.keep()
            model.storeAsNew()
            model.keep()
            model.leave()
        }
        until { note.id != id }
        assertSame(field, note.body)
        note.body.write(" 더")
        model.close()

        until { listed().map { it.body }.toSet() == setOf("다른 글", "처음 내 글 더") && notes.drafts().isEmpty() }
        assertEquals(emptyMap<String, OpenNote>(), model.waiting.value)
    }

    @Test
    fun `a note only read shows what it was changed to`() {
        val id = made("힙", "처음")
        val before = opened(id)

        elsewhere(id, "다른 글")

        until { note.typed.body == "다른 글" }
        assertNotSame(before, note)
        assertNull(note.told.value)
    }

    @Test
    fun `a note thrown away under what is typed says so, keeps it, and goes on once it is back`() {
        val id = made("힙", "처음")
        opened(id).body.write(" 내 글")
        trash(id)
        until { note.told.value == Told.TRASHED }
        model.close()
        until { id in model.waiting.value }
        opened(id)
        items.restore(EntityRef(MutableEntity.ITEM, id))
        until { note.told.value == null }
        model.close()

        until { listed() == listOf(NoteText("힙", "처음 내 글")) }
        opened(id)
        trash(id)
        until { model.open.value == null }
        assertEquals("one only read closes", emptyMap<String, OpenNote>(), model.waiting.value)
    }

    @Test
    fun `throwing away stores what is typed first, and a new note with no words only closes`() {
        val thrown = CopyOnWriteArrayList<Pair<String, String>>()
        model.start()
        model.throwAway { id, title -> thrown += id to title }
        until { model.open.value == null }
        assertEquals(emptyList<Any>(), thrown)

        model.start()
        val id = note.id
        note.body.write("힙의 조건")
        model.throwAway { it, title -> thrown += it to title }

        until { thrown.isNotEmpty() }
        assertNull(model.open.value)
        assertEquals(listOf(id to "힙의 조건"), thrown)
        assertEquals(listOf(NoteText("힙의 조건", "힙의 조건")), listed())

        opened(id).body.write(" 둘")
        store.fillDisk()
        model.throwAway { it, title -> thrown += it to title }
        until { note.told.value == Told.NOT_STORED }
        assertEquals("one that cannot be stored is not thrown away", 1, thrown.size)
        store.freeDisk()
    }

    @Test
    fun `what is typed on a note deleted for good ends, open or waiting`() {
        val (open, waiting) = made("하나", "1") to made("둘", "2")
        opened(waiting).body.write(" 비밀")
        trash(waiting)
        model.close()
        until { waiting in model.waiting.value }
        opened(open).body.write(" 비밀")
        until { notes.drafts().size == 2 }
        trash(open)
        owner.letGo(setOf(open, waiting))

        model.forgetGone()

        assertNull(model.open.value)
        assertEquals(emptyMap<String, OpenNote>(), model.waiting.value)
        assertEquals(emptyList<String>(), folder.list()!!.toList())
        Thread.sleep(600)
        assertEquals("and nothing late writes them again", emptyList<String>(), folder.list()!!.toList())
        assertEquals(emptyList<NoteText>(), listed())
    }

    @Test
    fun `a text longer than a row takes says so and waits`() {
        model.start()
        note.body.write("가".repeat(100_001))
        model.store()
        until { note.told.value == Told.TOO_LONG }
        note.body.edit { replace(0, 1, "") }
        Snapshot.sendApplyNotifications()
        model.store()

        until { note.told.value == Told.STORED }
        assertEquals(100_000, listed().single().body.length)
    }

    @Test
    fun `what was open is open again with its cursor, in the next process`() {
        val id = made("힙", "처음 둘째")
        opened(id).body.write(" 셋째")
        note.body.edit { selection = TextRange(2, 4) }
        until { notes.draft(id) != null }
        val saved = model.saved()!!

        killed()
        assertNull(model.saved())
        model.restore(saved)
        until { model.open.value != null }

        assertEquals("처음 둘째 셋째" to TextRange(2, 4), note.typed.body to note.body.selection)
        notes.keep(NoteDraft("00000009-0000-4000-8000-000000000009", NoteText("", "남은 글"), began = null))
        model.recover()
        until { notes.drafts().size == 1 }
        assertEquals("one open is the user's to end", id, notes.drafts().single().id)
        model.close()
        until { "처음 둘째 셋째" in listed().map { it.body } }
    }

    private fun TextFieldState.put(text: String) {
        edit { replace(0, length, text) }
        Snapshot.sendApplyNotifications()
    }

    /** All that was asked of the model so far is done, and what it puts off as well. */
    private fun settled() {
        Thread.sleep(900)
    }

    /** The note [id] with his own words on it, as another changes it. */
    private fun changed(own: String = " 내 글"): String {
        val id = made("힙", "처음")
        opened(id).body.write(own)
        until { notes.draft(id) != null }
        elsewhere(id, "다른 글")
        until { note.told.value == Told.CHANGED }
        return id
    }

    @Test
    fun `the user's own words taken back show what the note was changed to, and nothing writes the old ones`() {
        for (away in listOf(model::close, model::leave, model::store)) {
            changed()
            note.body.put("처음")
            until { note.typed.body == "다른 글" }
            assertNull("there is nothing to ask", note.told.value)
            repeat(2) { away() }
            settled()

            assertEquals("다른 글", listed().first().body)
        }
    }

    /** The store reads the note before the screen is told that it was changed. */
    @Test
    fun `a note only read is not written over with its old words by a store that waits`() {
        for (away in listOf(model::close, model::leave)) {
            val id = made("힙", "처음")
            opened(id)
            synchronized(notes) {
                model.leave()
                Thread.sleep(50)
                elsewhere(id, "다른 글")
            }
            away()
            settled()
            away()
            settled()

            assertEquals("다른 글", listed().first().body)
        }
    }

    @Test
    fun `a note stored as new is made once however often that is pressed, and closing at once leaves it stored`() {
        changed()
        model.storeAsNew()
        model.storeAsNew()
        model.close()
        settled()

        assertEquals(listOf("다른 글", "처음 내 글"), listed().map { it.body }.sorted())
        assertEquals(emptyMap<String, OpenNote>(), model.waiting.value)
    }

    @Test
    fun `a new note whose own draft has no room is said not to be there, over the question`() {
        val new = "00000009-0000-4000-8000-000000000009"
        val (full, model) = File(folder, "$new.json.partial/가득") to NotesModel(Notes(owner, folder) { new }, store.scope(Dispatchers.IO))
        val id = made("힙", "처음")
        model.open(id)
        until { model.open.value != null }
        model.open.value!!.body.write(" 내 글")
        elsewhere(id, "다른 글")
        until { model.open.value!!.told.value == Told.CHANGED }
        full.mkdirs()

        model.storeAsNew()

        until { model.open.value!!.told.value == Told.NOT_STORED }
        assertEquals(Told.CHANGED, model.open.value!!.asked.value)
        full.parentFile!!.deleteRecursively()
        model.storeAsNew()
        until { listed().map { it.body }.toSet() == setOf("다른 글", "처음 내 글") }
    }

    @Test
    fun `a text too long is no new note either, and the question waits under what is said of it`() {
        for (length in listOf(150_000, 700_000)) {
            val id = changed()
            note.body.write("가".repeat(length))
            model.storeAsNew()
            until { note.told.value == Told.TOO_LONG }
            assertEquals(id to Told.CHANGED, note.id to note.asked.value)

            note.body.put("처음 짧게")
            until { note.told.value == Told.CHANGED }
            model.storeAsNew()
            until { listed().any { it.body == "처음 짧게" } }
            model.close()
            until { model.open.value == null }
            items.items().forEach { trash(it.id) }
        }
    }

    @Test
    fun `the question goes as the two texts are the same`() {
        val id = changed()
        elsewhere(id, "처음 내 글", "힙")
        until { note.told.value == null }
        assertEquals("처음 내 글", note.typed.body)
        elsewhere(id, "또 다른 글")
        until { note.typed.body == "또 다른 글" }
    }

    @Test
    fun `a disk that was full and is not any more leaves the question`() {
        val id = changed()
        block(id)
        note.body.write("1")
        until { note.told.value == Told.NOT_KEPT }
        File(folder, "$id.json.partial").deleteRecursively()
        note.body.write("2")

        until { note.told.value == Told.CHANGED }
    }

    /** The store may fail at a question too. */
    @Test
    fun `what is typed waits where the store answers no question as the note closes`() {
        val id = made("힙", "처음")
        opened(id).body.write(" 내 글")
        val database = store.db.openHelper.writableDatabase
        database.execSQL("ALTER TABLE tombstone RENAME TO lost")
        model.close()
        until { id in model.waiting.value }
        settled()
        assertEquals("처음 내 글", model.waiting.value.getValue(id).typed.body)
        assertEquals(Told.NOT_KEPT, model.waiting.value.getValue(id).told.value)
        database.execSQL("ALTER TABLE lost RENAME TO tombstone")
        model.recover()

        until { listed().single().body == "처음 내 글" && model.waiting.value.isEmpty() }
    }

    @Test
    fun `half a letter that was pasted is stored as one unknown, and all else as it is`() {
        model.start()
        note.body.write("가\uD83D나 \uD83D\uDE00 \uDE00")
        model.store()
        until { note.told.value == Told.STORED }
        model.close()
        settled()

        assertEquals("가\uFFFD나 \uD83D\uDE00 \uFFFD", listed().single().body)
        assertEquals("once", 1, store.db.applied().size)
    }

    /** D11: a row has line feeds and NFC, and the field what was pasted. The two are the same words, so no later store writes them again. */
    @Test
    fun `a text pasted in another form is stored in the one of the contract, once`() {
        for ((pasted, kept) in listOf("\u1112\u1161\u11ab\u1100\u1173\u11af" to "한글", "가\r\n나\r다" to "가\n나\n다", "가\u0000나" to "가\u0000나")) {
            val before = store.db.applied().size
            model.start()
            val id = note.id
            note.body.write(pasted)
            model.store()
            until { note.told.value == Told.STORED }
            repeat(2) { model.leave() }
            model.close()
            settled()
            assertEquals(kept, (notes.standing(id) as Notes.Standing.Here).text.body)
            opened(id)
            model.store()
            model.close()
            settled()

            assertEquals("one store for ${pasted.map { it.code }}", before + 1, store.db.applied().size)
        }
    }

    @Test
    fun `what is asked for and is not there leaves none open`() {
        opened(made("힙", "처음"))
        model.open("00000009-0000-4000-8000-000000000009")
        assertEquals("00000009-0000-4000-8000-000000000009", model.openId)

        until { model.open.value == null }
        assertNull(model.openId)
    }

    @Test
    fun `a letter typed as another's words come is asked about, and not lost`() {
        val id = made("힙", "처음")
        val before = opened(id)
        elsewhere(id, "다른 글")
        until { note !== before }
        before.body.write("!")

        until { note === before && note.told.value == Told.CHANGED }
        assertEquals("처음!", note.typed.body)
    }
}
