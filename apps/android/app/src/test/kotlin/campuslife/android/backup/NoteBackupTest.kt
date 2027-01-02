package campuslife.android.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CachedRow
import campuslife.android.data.NoteDraft
import campuslife.android.data.NoteText
import campuslife.android.data.Notes
import campuslife.android.data.ask
import campuslife.android.data.emptyFolder
import campuslife.android.data.memoryDatabase
import campuslife.android.data.ownerOf
import campuslife.android.github.FakeGitHub
import campuslife.wire.CreateRelation
import campuslife.wire.CreateTag
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.TagData
import campuslife.wire.wireJson
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** What a note is in the repository (#310, #312). */
@RunWith(AndroidJUnit4::class)
class NoteBackupTest {
    @get:Rule
    val gitHub = FakeGitHub()

    @get:Rule
    val folder = TemporaryFolder()

    private val rig by lazy { PhoneRig(gitHub, folder.root) }
    private val other = memoryDatabase()

    @After
    fun close() {
        rig.close()
        other.close()
    }

    @Test
    fun `a note backed up and read back is the same, with what it cites, its tag and what it is of`() {
        val owner = rig.phone.owner
        val notes = Notes(owner, folder.newFolder())
        val (course, note, tag) = List(3) { UUID.randomUUID().toString() }
        notes.store(NoteDraft(course, NoteText("", "이어지는 노트"), began = null))
        val text = NoteText("힙과 \"트리\"", "첫 줄[^t1]\n\n  들여 쓴 줄\t끝 \\ 😀\u0000\n마지막 줄 \n")
        notes.store(NoteDraft(note, text, began = null, fields = wireJson.parseToJsonElement(FIELDS).jsonObject))
        notes.store(NoteDraft(note, NoteText(text.title, text.body + "고친 줄"), began = text))
        owner.write {
            apply(CreateTag(UUID.randomUUID().toString(), tag, TagData("시험", "#112233")))
            for ((type, to) in listOf(RelationType.TAGGED to "tag:$tag", RelationType.EVIDENCE to "item:$course")) {
                apply(CreateRelation(UUID.randomUUID().toString(), "item:$note|${type.value}|$to", RelationData("item:$note", type, to)))
            }
        }

        assertEquals(Backups.Ran.ENDED, runBlocking { rig.backups.run() })

        assertEquals("every row, as the phone has it", rig.rows(), rig.backedUp())
        for ((path, file) in rig.net.repo.git.filesOf(rig.net.head)) if (path.startsWith("campuslife/rows/")) {
            val row = wireJson.parseToJsonElement(file).jsonObject
            other.cache().put(CachedRow(row.getValue("entity").jsonPrimitive.content, row.getValue("id").jsonPrimitive.content, row.getValue("rev").jsonPrimitive.content.toLong(), row.getValue("data").toString()))
        }
        assertEquals(5, other.cache().rows().size)
        val read = Notes(ownerOf(other), emptyFolder())
        assertEquals(Notes.Standing.Here(NoteText(text.title, text.body + "고친 줄")), read.standing(note))
        assertEquals(runBlocking { notes.observe().first() }, runBlocking { read.observe().first() })
        assertEquals(wireJson.parseToJsonElement(FIELDS), wireJson.parseToJsonElement(other.cache().get("item", note)!!.data).jsonObject.getValue("fields"))
        assertEquals(rig.phone.db.cache().relationsFrom("item:$note").toSet(), other.cache().relationsFrom("item:$note").toSet())
        assertEquals(rig.phone.db.ask("SELECT data FROM entity_cache WHERE entity = 'tag'"), other.ask("SELECT data FROM entity_cache WHERE entity = 'tag'"))
    }

    private companion object {
        const val FIELDS = """{"refs":[{"key":"t1","locators":[{"v":1,"kind":"media_time","capture":"00000001-0000-4000-8000-000000000001","start_ms":1,"end_ms":1}]}]}"""
    }
}
