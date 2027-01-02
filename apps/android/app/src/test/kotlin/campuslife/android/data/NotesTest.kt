package campuslife.android.data

import android.database.SQLException
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.Notes.Outcome
import campuslife.android.data.Notes.Standing
import campuslife.android.ui.ModelStore
import campuslife.wire.CreateItem
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Patch
import campuslife.wire.wireJson
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The notes and the drafts of them, over the store: what is typed is in one of the two, and no note is made twice. */
@RunWith(AndroidJUnit4::class)
class NotesTest {
    private val disk = ModelStore(memoryDatabase())
    private val db = disk.db
    private val owner = ownerOf(db)
    private val items = UserData(owner)
    private val folder = emptyFolder()
    private val notes = Notes(owner, folder)
    private val id = UUID.randomUUID().toString()

    @Before
    fun noFolderYet() {
        folder.deleteRecursively()
    }

    @After
    fun close() = disk.close()

    private fun new(title: String = "", body: String = "", id: String = this.id) = NoteDraft(id, NoteText(title, body), began = null)

    private fun made(title: String, body: String? = null, fields: String = "{}"): String =
        items.create(ItemData(ItemKind.NOTE, title, body = body, fields = wireJson.parseToJsonElement(fields).jsonObject))

    /** What is typed over the note [id] as it stands. */
    private fun over(id: String, title: String? = null, body: String? = null): NoteDraft {
        val now = (notes.standing(id) as Standing.Here).text
        return NoteDraft(id, now.shown().let { NoteText(title ?: it.title, body ?: it.body) }, began = now)
    }

    private fun trash(id: String) = items.delete(EntityRef(MutableEntity.ITEM, id))

    private fun listed() = runBlocking { notes.observe().first() }

    private fun row(id: String): JsonObject = wireJson.parseToJsonElement(db.cache().get("item", id)!!.data).jsonObject

    /** A process that ended, and the next with what it left. */
    private fun again() = Notes(owner, folder)

    @Test
    fun `a new note is stored with its title and its text, and its draft ends`() {
        notes.keep(new("3주차", "힙과 우선순위 큐"))
        assertEquals(new("3주차", "힙과 우선순위 큐"), again().draft(id))

        assertEquals(Outcome.Stored(NoteText("3주차", "힙과 우선순위 큐")), notes.store(new("3주차", "힙과 우선순위 큐")))

        assertEquals(listOf(id to NoteText("3주차", "힙과 우선순위 큐")), listed().map { it.id to it.text })
        assertEquals(emptyList<NoteDraft>(), notes.drafts())
        assertEquals(emptyList<String>(), folder.list()!!.toList())
    }

    @Test
    fun `a note with no title typed is called by its first line with words, as long as none is typed`() {
        notes.store(new(body = "\n\n## 힙의 조건\n부모가 더 크다"))
        assertEquals(NoteText("힙의 조건", "\n\n## 힙의 조건\n부모가 더 크다"), listed().single().text)
        assertEquals("the title is not one to type on", "", over(id).typed.title)

        notes.store(over(id, body = "# 우선순위 큐\n힙"))
        assertEquals("우선순위 큐", listed().single().text.title)
        notes.store(over(id, title = "4주차"))
        notes.store(over(id, body = "다른 첫 줄"))

        assertEquals(NoteText("4주차", "다른 첫 줄"), listed().single().text)
    }

    @Test
    fun `a name from the text is no longer than a line, and is cut between letters`() {
        val family = "👨‍👩‍👧"
        assertEquals("가".repeat(79), NoteText.nameOf("가".repeat(79) + family))
        assertEquals("", NoteText.nameOf(" \n\t\n"))
        assertEquals("#태그", NoteText.nameOf("#태그"))
    }

    @Test
    fun `a new note with no words makes nothing, and one emptied stays and keeps its name`() {
        notes.keep(new(" ", "\n"))
        assertEquals(Outcome.Nothing, notes.store(new(" ", "\n")))
        assertEquals(emptyList<Any>(), db.applied())
        assertEquals(emptyList<NoteDraft>(), notes.drafts())

        val note = made("힙", "힙의 조건")
        assertEquals(Outcome.Stored(NoteText("힙", "")), notes.store(over(note, title = "", body = "")))
        assertEquals(listOf(note to NoteText("힙", "")), listed().map { it.id to it.text })
        assertEquals("a second time there is nothing to change", 2, db.applied().size.also { notes.store(over(note)) })
        assertEquals(2, db.applied().size)
    }

    /** Only what was there as the user was asked is written over. */
    @Test
    fun `a note changed again after the question is asked about again`() {
        val note = made("힙", "처음")
        val draft = over(note, body = "내 글")
        notes.store(over(note, body = "다른 글"))
        val asked = (notes.store(draft) as Outcome.Changed).now
        notes.store(over(note, body = "또 다른 글"))

        assertEquals(Outcome.Changed(NoteText("힙", "또 다른 글")), notes.store(draft, over = asked))
        assertEquals(Outcome.Stored(NoteText("힙", "내 글")), notes.store(draft, over = NoteText("힙", "또 다른 글")))
    }

    @Test
    fun `with nothing typed it is said what the note says, and nothing is written`() {
        val note = made("힙", "처음")
        val draft = over(note)
        notes.store(over(note, body = "다른 글"))

        assertEquals(Outcome.Newer(NoteText("힙", "다른 글")), notes.store(draft))
        assertEquals(2, db.applied().size)
    }

    @Test
    fun `nothing is written when nothing changed`() {
        // What another client made, with spaces this one would not write.
        val note = made(" 힙 ", "힙의 조건 \n")
        assertFalse(over(note).isTyped)
        assertEquals(Outcome.Nothing, notes.store(over(note)))
        assertEquals("typed and taken back", Outcome.Nothing, notes.store(over(note, body = "힙의 조건 \r\n")))

        assertEquals(1, db.applied().size)
        assertEquals(emptyList<NoteDraft>(), notes.drafts())
    }

    @Test
    fun `a change is of what was typed alone, and what the note cites and is tied to stays`() {
        val fields = """{"refs":[{"key":"t1","locators":[{"v":1,"kind":"media_time","capture":"00000001-0000-4000-8000-000000000001","start_ms":61000,"end_ms":61000}]}],"input_artifacts":["00000002-0000-4000-8000-000000000002"]}"""
        val note = made("3주차", "힙[^t1]", fields)
        val before = row(note)

        notes.store(over(note, body = "힙[^t1]과 정렬"))

        val after = row(note)
        assertEquals(before - setOf("body", "rev"), after - setOf("body", "rev"))
        assertEquals(wireJson.parseToJsonElement(fields), after["fields"])
        assertEquals(setOf("body"), (db.applied().last() as Patch).set.keys)
    }

    @Test
    fun `what is pasted is stored as the contract has it`() {
        notes.store(new("한\n글".decomposed(), "한글\r\n둘째\r셋째".decomposed()))

        assertEquals(NoteText("한 글", "한글\n둘째\n셋째"), listed().single().text)
        assertFalse("and is not a change then", NoteDraft(id, NoteText("한 글", "한글\r\n둘째\r셋째".decomposed()), NoteText("한 글", "한글\n둘째\n셋째")).isTyped)
    }

    private fun String.decomposed() = java.text.Normalizer.normalize(this, java.text.Normalizer.Form.NFD)

    /** The process died once the note was stored and before its draft ended: the file is as it was. */
    @Test
    fun `a death between the note and the end of its draft leaves one note`() {
        val draft = new(body = "힙의 조건")
        notes.store(draft)
        notes.keep(draft)

        for (left in again().drafts()) assertEquals(Outcome.Stored(NoteText("힙의 조건", "힙의 조건")), again().store(left))

        assertEquals(1, db.applied().size)
        assertEquals(emptyList<NoteDraft>(), again().drafts())

        val typed = over(id, body = "힙의 조건 둘")
        notes.store(typed)
        notes.keep(typed)
        for (left in again().drafts()) again().store(left)
        assertEquals(2, db.applied().size)
        assertEquals(emptyList<NoteDraft>(), again().drafts())
    }

    /** What dies in the store dies with the words in the file: whatever fails there finds them written. */
    @Test
    fun `the draft is in its file before the note is stored`() {
        disk.fillDisk()
        assertThrows(SQLException::class.java) { notes.store(new(body = "힙의 조건")) }
        disk.freeDisk()

        assertEquals(new(body = "힙의 조건"), again().drafts().single())
        assertEquals(Outcome.Stored(NoteText("힙의 조건", "힙의 조건")), again().store(again().drafts().single()))
    }

    @Test
    fun `a draft that cannot be written leaves the one before, and the note is stored without it`() {
        notes.keep(new(body = "힙"))
        // A folder where the file is first written.
        File(folder, "$id.json.partial/가득").mkdirs()

        assertThrows(IOException::class.java) { notes.keep(new(body = "힙의 조건")) }
        assertEquals(new(body = "힙"), notes.draft(id))
        assertEquals(Outcome.Stored(NoteText("힙의 조건", "힙의 조건")), notes.store(new(body = "힙의 조건")))

        assertNull(notes.draft(id))
    }

    @Test
    fun `a note that changed meanwhile is not written over, and what was typed stays`() {
        val note = made("힙", "처음")
        val draft = over(note, body = "내가 적은 글")
        notes.store(over(note, body = "다른 곳의 글"))

        assertEquals(Outcome.Changed(NoteText("힙", "다른 곳의 글")), notes.store(draft))

        assertEquals("다른 곳의 글", listed().single().text.body)
        assertEquals(draft, again().draft(note))
        assertEquals("over what is there now it is", Outcome.Stored(NoteText("힙", "내가 적은 글")), notes.store(draft.copy(began = listed().single().text)))
    }

    @Test
    fun `what was typed over another's change can be a note of its own, which cites the same`() {
        val fields = """{"refs":[{"key":"t1","locators":[{"v":1,"kind":"media_time","capture":"00000001-0000-4000-8000-000000000001","start_ms":1,"end_ms":1}]}]}"""
        val note = made("힙", "처음[^t1]", fields)
        val draft = over(note, body = "처음[^t1] 내가 적은 글")
        notes.store(over(note, body = "다른 곳의 글"))
        notes.keep(draft)

        val new = notes.asNew(draft)!!
        assertEquals("the one is in a draft before there is a row", listOf(new), again().drafts())
        notes.store(new)
        val other = new.id

        assertEquals(setOf(note to "다른 곳의 글", other to "처음[^t1] 내가 적은 글"), listed().map { it.id to it.text.body }.toSet())
        assertEquals(wireJson.parseToJsonElement(fields), row(other)["fields"])
        assertEquals(emptyList<NoteDraft>(), notes.drafts())
    }

    /** The draft says which note it is to be before anything else is written, and ends last. */
    @Test
    fun `a death anywhere on the way to a note of its own leaves one`() {
        val (folders, other) = List(4) { emptyFolder() } to "00000009-0000-4000-8000-000000000009"
        for ((at, folder) in folders.withIndex()) {
            val note = made("힙", "처음[^t1]", FIELDS)
            val draft = over(note, body = "처음[^t1] 내가 적은 글 $at")
            notes.store(over(note, body = "다른 곳의 글"))
            val id = other.replaceRange(0, 1, "$at")
            val dying = Notes(owner, folder)
            dying.keep(draft.copy(asNew = id))
            val new = NoteDraft(id, draft.typed, began = null, fields = wireJson.parseToJsonElement(FIELDS).jsonObject)
            if (at > 0) dying.keep(new)
            if (at > 1) dying.store(new)
            if (at > 2) dying.store(NoteDraft(id, NoteText("", "고친 글 $at"), began = new.wanted))

            val next = Notes(owner, folder)
            if (at == 1) assertEquals("opened before all are read", null, next.draft(note))
            next.drafts().forEach(next::store)
            next.drafts().forEach(next::store)

            assertEquals(emptyList<String>(), folder.list()!!.toList())
            assertEquals(if (at > 2) "고친 글 $at" else "처음[^t1] 내가 적은 글 $at", (notes.standing(id) as Standing.Here).text.body)
            assertEquals(wireJson.parseToJsonElement(FIELDS), row(id)["fields"])
        }
        assertEquals("two for each", 8, listed().size)
    }

    @Test
    fun `a note of its own that has no room for its draft is none yet, and the next start goes on to the same one`() {
        val (note, new) = made("힙", "처음") to "00000009-0000-4000-8000-000000000009"
        val draft = over(note, body = "처음 내가 적은 글")
        val full = File(folder, "$new.json.partial/가득").apply { mkdirs() }

        assertThrows(IOException::class.java) { Notes(owner, folder) { new }.asNew(draft) }
        assertEquals("the words are where they were", listOf("$note.json"), folder.list()!!.filter { it.endsWith(".json") })
        full.parentFile!!.deleteRecursively()

        assertEquals(listOf(new to draft.typed), again().drafts().map { it.id to it.typed })
        assertEquals(listOf("$new.json"), folder.list()!!.toList())
    }

    @Test
    fun `no note is made of what was typed on one that is gone for good`() {
        val note = made("힙", "처음")
        val draft = over(note, body = "더 적은 글")
        notes.keep(draft.copy(asNew = id))
        trash(note)
        owner.letGo(setOf(note))

        assertEquals(null, notes.asNew(draft))
        assertEquals(emptyList<NoteDraft>(), notes.drafts())
        assertEquals(emptyList<String>(), folder.list()!!.toList())
    }

    @Test
    fun `what is typed on a note in the trash waits for it, and is stored once it is back`() {
        val note = made("힙", "처음")
        val draft = over(note, body = "더 적은 글")
        trash(note)

        assertEquals(Outcome.Trashed, notes.store(draft))
        assertEquals(draft, again().draft(note))
        assertEquals("with nothing typed there is nothing to wait", Outcome.Nothing, notes.store(NoteDraft(note, NoteText("", "처음"), NoteText("처음", "처음"))))
        notes.keep(draft)
        items.restore(EntityRef(MutableEntity.ITEM, note))

        assertEquals(Outcome.Stored(NoteText("힙", "더 적은 글")), again().store(again().drafts().single()))
    }

    @Test
    fun `a note deleted for good takes its draft along, and none is written of it after`() {
        val (gone, stays) = List(2) { made("힙 $it", "처음") }
        val drafts = listOf(gone, stays).map { over(it, body = "더 적은 글") }
        drafts.forEach(notes::keep)
        File(folder, "$gone.json.partial").writeText("더 적")
        trash(gone)
        owner.letGo(setOf(gone))

        notes.forgetGone()

        assertEquals(listOf("$stays.json"), folder.list()!!.toList())
        notes.keep(drafts.first())
        assertEquals(listOf("$stays.json"), folder.list()!!.toList())
        assertEquals(Outcome.Gone, notes.store(drafts.first()))
        assertEquals(listOf("$stays.json"), folder.list()!!.toList())
        assertEquals(listOf(stays), listed().map { it.id })
    }

    /** A damaged database took the row along, and the draft is all there is. */
    @Test
    fun `what was typed on a note that is lost is a note again`() {
        val draft = NoteDraft(id, NoteText("힙", "더 적은 글"), NoteText("힙", "처음"))
        notes.keep(draft)
        notes.forgetGone()

        assertEquals(Outcome.Stored(NoteText("힙", "더 적은 글")), notes.store(notes.drafts().single()))
        assertEquals(Outcome.Nothing, notes.store(new(id = UUID.randomUUID().toString())))
        assertEquals(listOf(id), listed().map { it.id })
    }

    @Test
    fun `a text longer than a row takes is not stored and waits in its draft`() {
        val long = new("긴 글", "가".repeat(100_001))

        assertEquals(Outcome.TooLong, notes.store(long))

        assertEquals(long, again().draft(id))
        assertEquals(emptyList<Any>(), db.applied())
        assertTrue(notes.store(new("긴 글", "가".repeat(100_000))) is Outcome.Stored)
    }

    @Test
    fun `a draft that cannot be read is put aside, and keeps no other from being read or written`() {
        notes.keep(new(body = "힙의 조건"))
        val note = made("힙", "처음")
        File(folder, "$note.json").writeText("{\"title\":\"힙\"")
        assertEquals(listOf(id), notes.drafts().map { it.id })
        File(folder, "$note.json").writeText("[]")
        assertEquals(null, notes.draft(note))

        // Opened, typed on and closed.
        notes.keep(over(note))
        notes.keep(over(note, body = "더 적은 글"))
        notes.store(over(note, body = "더 적은 글"))

        assertEquals(setOf("$id.json", "$note.aside-1", "$note.aside-2"), folder.list()!!.toSet())
        assertEquals("{\"title\":\"힙\"", File(folder, "$note.aside-1").readText())
        assertEquals(emptyList<NoteDraft>(), Notes(owner, File(folder, "none")).drafts())

        // A later build, or a disk that answers again, reads it.
        File(folder, "$note.aside-1").writeText("{\"title\":\"힙\",\"body\":\"지난 글\"}")
        assertEquals(setOf("힙의 조건", "지난 글"), notes.drafts().map { it.typed.body }.toSet())
        trash(note)
        owner.letGo(setOf(note))
        notes.forgetGone()
        assertEquals("and it goes with its note", listOf("$id.json"), folder.list()!!.toList())
    }

    @Test
    fun `the list is of notes alone, the last written first, and none in the trash`() {
        val ids = listOf("하나", "둘", "셋").map { made(it, "본문") }
        items.create(ItemData(ItemKind.OPPORTUNITY, "장학금", fields = JsonObject(emptyMap())))
        notes.store(over(ids[0], body = "고친 본문"))
        trash(ids[1])

        assertEquals(listOf(ids[0], ids[2]), listed().map { it.id })
        assertEquals(4, db.applied().count { it is CreateItem })
    }

    private companion object {
        const val FIELDS = """{"refs":[{"key":"t1","locators":[{"v":1,"kind":"media_time","capture":"00000001-0000-4000-8000-000000000001","start_ms":1,"end_ms":1}]}]}"""
    }
}
