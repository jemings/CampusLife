package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.owner.contentOfWhatIsGone
import campuslife.wire.CreateRelation
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Progress
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.TaskFields
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What was thrown away is found in the trash, comes back as it was, or goes for good with all that was written of it. */
@RunWith(AndroidJUnit4::class)
class TrashTest {
    private val db = memoryDatabase()
    private val time = PhoneTime()
    private val owner = ownerOf(db, clock = time)
    private var wrote = 0
    private val items = UserData(owner) { wrote++ }
    private val trash = Trash(owner) { wrote++ }

    @After
    fun close() = db.close()

    private fun task(title: String, body: String? = null) = items.create(ItemData(ItemKind.TASK, title, body = body, fields = TaskFields(Progress.PLANNED).toJson()))

    private fun ref(id: String) = EntityRef(MutableEntity.ITEM, id)

    private fun listed(): List<Trash.Entry> = runBlocking { trash.observe().first() }

    private fun rows() = db.everything().getValue("entity_cache")

    @Test
    fun `what was thrown away is listed with its kind and when, the last first`() {
        val first = task("먼저 버린 일")
        val last = items.create(ItemData(ItemKind.NOTE, "나중에 버린 메모", fields = JsonObject(emptyMap())))
        task("버리지 않은 일")
        items.delete(ref(first))
        time.pass(Duration.ofDays(1))
        items.delete(ref(last))

        val day = Instant.parse("2026-03-02T01:00:00Z")
        assertEquals(
            listOf(
                Trash.Entry(last, ItemKind.NOTE, "나중에 버린 메모", day + Duration.ofDays(1)),
                Trash.Entry(first, ItemKind.TASK, "먼저 버린 일", day),
            ),
            listed(),
        )
        assertEquals("thirty days by the clock at the least", Instant.parse("2026-04-01T01:00:00Z"), listed().last().staysUntil)
    }

    @Test
    fun `what is brought back is where it was, with all that hung on it`() {
        val id = task("과제 읽기", "3장")
        val other = task("다른 일")
        owner.write { apply(CreateRelation(UUID.randomUUID().toString(), "item:$other|about|item:$id", RelationData("item:$other", RelationType.ABOUT, "item:$id"))) }
        val before = items.items().map { it.row - "rev" - "updated_at" }
        items.delete(ref(id))
        wrote = 0

        items.restore(ref(id))

        assertEquals(emptyList<Trash.Entry>(), listed())
        assertEquals(before, items.items().map { it.row - "rev" - "updated_at" })
        assertEquals(listOf("item:$other|about|item:$id"), db.cache().abouts())
        assertEquals("the alarms are planned again", 1, wrote)
    }

    @Test
    fun `what is not in the trash is not brought back`() {
        assertThrows(IllegalArgumentException::class.java) { items.restore(ref(task("그대로 있는 일"))) }
        assertThrows(NotHeld::class.java) { items.restore(ref(HubRows.id(9))) }
    }

    @Test
    fun `what is deleted for good leaves no word of it, and nothing else goes`() {
        val gone = task("남기지 않을 말", "비밀 하나")
        val alsoInTrash = task("휴지통에 남을 일")
        val shown = task("쓰던 일")
        items.patch(ref(gone), UserData.Drawn(mapOf("title" to JsonPrimitive("남기지 않을 말")))) { mapOf("title" to JsonPrimitive("비밀 둘")) }
        for (id in listOf(gone, alsoInTrash)) items.delete(ref(id))
        val others = rows().filter { it[1] != gone }

        assertEquals(setOf(gone), trash.deleteForGood(setOf(gone, shown)))

        assertEquals(others, rows())
        assertEquals(listOf(alsoInTrash), listed().map { it.id })
        val left = db.everything().toString()
        for (word in listOf("남기지 않을", "비밀")) assertFalse(word, word in left)
        assertEquals(emptyList<String>(), contentOfWhatIsGone(RoomSeededStore(db).state()))
    }

    /** The user has two values of it to choose from, and no screen of this phone asks yet (#316). */
    @Test
    fun `what a conflict keeps says so and stays`() {
        val id = db.hold(HubRows.course(1, "두 값이 있는 과목", deleted = true).data)
        db.hold(
            """{"id":"${HubRows.id(2)}","rev":1,"entity_ref":"item:$id","mutation_id":"${HubRows.id(3)}",
                "set":{"title":{"from":"가","to":"나"}},"created_at":"2026-03-02T00:00:00.000Z"}""",
            "conflict_record",
        )

        assertEquals(listOf(true), listed().map { it.isHeld })
        assertEquals(emptySet<String>(), trash.deleteForGood(setOf(id)))
        assertEquals(1, listed().size)
    }
}
