package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.agenda.ItemEdits
import campuslife.wire.CourseFields
import campuslife.wire.CreateItem
import campuslife.wire.CreateRelation
import campuslife.wire.Delete
import campuslife.wire.Item
import campuslife.wire.ItemData
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Mutation
import campuslife.wire.Patch
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import campuslife.wire.textHash
import campuslife.wire.wireJson
import java.text.Normalizer
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UserDataTest {
    private val db = memoryDatabase()
    private val items = UserData(db)

    @After
    fun close() = db.close()

    @Test
    fun `a created item shows at once, and is a row of the owner's`() {
        val fields = CourseFields(room = "공학관 301").toJson()
        val id = items.create(ItemData(kind = ItemKind.COURSE, title = "자료구조", fields = fields))

        val shown = shown().single()
        assertEquals(id to "자료구조", shown.id to shown.title)
        assertEquals(CourseFields(room = "공학관 301"), shown.typedFields())
        val create = sent().single() as CreateItem
        assertEquals(id, create.id)
        assertEquals(ItemData(kind = ItemKind.COURSE, title = "자료구조", fields = fields), create.data)
        assertEquals(listOf(listOf(id, "1")), db.ask("SELECT id, rev FROM entity_cache"))
    }

    /** #117 decision 7: a repeat's Items are stored in one transaction, all or none, and replanned once. */
    @Test
    fun `createAll stores every Item in one transaction, in order, and reports one write`() {
        var writes = 0
        val all = UserData(db) { writes += 1 }
        val made = (1..3).map { ItemData(kind = ItemKind.EVENT, title = "스터디 $it", fields = JsonObject(emptyMap())) }

        val ids = all.createAll(made)

        assertEquals(1, writes)
        val creates = sent().map { it as CreateItem }
        assertEquals(ids, creates.map { it.id })
        assertEquals(made, creates.map { it.data })
    }

    @Test
    fun `an Item made about a lecture is tied to it in one write, and made alone once that is in the trash`() {
        var writes = 0
        val all = UserData(db) { writes += 1 }
        val card = ItemData(kind = ItemKind.FLASHCARD, title = "루트란?", fields = JsonObject(emptyMap()))
        db.cache().put(HubRows.lecture(1, "트리", course = 5))

        val tied = all.createAll(listOf(card), about = HubRows.id(1)).single()
        assertEquals(1, writes)
        db.cache().put(HubRows.lecture(1, "트리", course = 5, deleted = true))
        val alone = all.createAll(listOf(card), about = HubRows.id(1)).single()

        assertEquals(listOf("item:$tied|about|item:${HubRows.id(1)}"), sent().filterIsInstance<CreateRelation>().map { it.id })
        assertEquals(setOf(tied, alone), all.items().map { it.id }.toSet())
    }

    @Test
    fun `the Items createAll makes and their creates take UUIDv4 ids made there, one each`() {
        val made = List(3) { ItemData(kind = ItemKind.EVENT, title = "스터디", fields = JsonObject(emptyMap())) }

        val ids = items.createAll(made)

        val creates = sent().map { it as CreateItem }
        for (id in ids + creates.map { it.mutationId }) {
            val uuid = UUID.fromString(id)
            assertEquals(id, 4, uuid.version())
            assertEquals(id, 2, uuid.variant())
        }
        assertEquals(6, (ids + creates.map { it.mutationId }).toSet().size)
    }

    @Test
    fun `what is stored is reported stored when what follows a write fails`() {
        val broken = UserData(db) { throw IllegalStateException("no WorkManager") }
        fun course(title: String) = ItemData(kind = ItemKind.COURSE, title = title, fields = JsonObject(emptyMap()))

        val one = broken.create(course("자료구조"))
        val more = broken.createAll(listOf(course("선형대수"), course("확률과 통계")))
        val found = broken.findOrCreate(course("운영체제")) { it.title == "운영체제" }
        edit(one, mapOf("title" to JsonPrimitive("자료구조론")), broken)
        broken.delete(ref(found))

        assertEquals(mapOf(one to "자료구조론") + more.zip(listOf("선형대수", "확률과 통계")), shown().associate { it.id to it.title })
    }

    @Test
    fun `createAll with one Item refused stores none of them and reports no write`() {
        var writes = 0
        val all = UserData(db) { writes += 1 }
        val made = listOf(
            ItemData(kind = ItemKind.EVENT, title = "스터디 1", fields = JsonObject(emptyMap())),
            ItemData(kind = ItemKind.EVENT, title = "", fields = JsonObject(emptyMap())),
        )

        assertThrows(IllegalArgumentException::class.java) { all.createAll(made) }

        assertEquals(0, writes)
        assertEquals(emptyList<Mutation>(), sent())
        assertEquals(emptyList<UserData.ItemView>(), shown())
    }

    /** No other device writes until #316; what a patch goes over is asked all the same, for a screen that is behind. */
    @Test
    fun `a value that came since the screen was drawn is kept, and the one chosen is with it in a conflict`() {
        val id = cached(title = "A", fields = CourseFields(room = "1"))
        val drawn = UserData.Drawn(mapOf("title" to JsonPrimitive("A"), "fields.room" to JsonPrimitive("1")), items.item(id)!!.mark)
        db.hold(item(id, title = "C", fields = CourseFields(room = "1")))

        items.patch(ref(id), drawn) { mapOf("title" to JsonPrimitive("B"), "fields.room" to JsonPrimitive("2")) }

        assertEquals("C" to CourseFields(room = "2"), shown().single().let { it.title to it.typedFields() })
        val record = db.ask("SELECT data FROM entity_cache WHERE entity = 'conflict_record'").single().single()!!
        assertTrue(record, """"B"""" in record && """"title"""" in record)
    }

    @Test
    fun `a patch says what was shown as from`() {
        val id = cached(title = "A", fields = CourseFields(room = "301"))

        edit(
            id,
            mapOf("title" to JsonPrimitive("B"), "fields.room" to JsonNull, "fields.instructor" to JsonPrimitive("김교수")),
        )

        val patch = sent().single() as Patch
        assertEquals(ref(id), EntityRef(patch.entity, patch.id))
        assertEquals(
            mapOf(
                "title" to SetEntry(Seen.Value(JsonPrimitive("A")), JsonPrimitive("B")),
                "fields.room" to SetEntry(Seen.Value(JsonPrimitive("301")), JsonNull),
                "fields.instructor" to SetEntry(Seen.Value(JsonNull), JsonPrimitive("김교수")),
            ),
            patch.set,
        )
        assertEquals(CourseFields(instructor = "김교수"), shown().single().typedFields())
    }

    @Test
    fun `an edit of a card keeps the block it names`() {
        val id = UUID.randomUUID().toString()
        val fields = buildJsonObject {
            put("forked_from_artifact", NOTE)
            put("forked_from_block", BLOCK)
        }
        db.hold(wireJson.encodeToString(Item.serializer(), Item(id = id, kind = ItemKind.FLASHCARD, schemaVersion = 1, title = "스택은?", fields = fields, rev = 1)))

        edit(id, mapOf("title" to JsonPrimitive("큐는?")))

        assertEquals(setOf("title"), (sent().single() as Patch).set.keys)
        assertEquals("큐는?" to fields as JsonElement?, shown().single().let { it.title to it.row["fields"] })
    }

    @Test
    fun `a patch made on the drawing before the last one compares with that one`() {
        val id = cached(title = "A")
        edit(id, mapOf("title" to JsonPrimitive("B")))
        edit(id, mapOf("title" to JsonPrimitive("C")))

        assertEquals(
            listOf(
                SetEntry(Seen.Value(JsonPrimitive("A")), JsonPrimitive("B")),
                SetEntry(Seen.Value(JsonPrimitive("B")), JsonPrimitive("C")),
            ),
            sent().map { (it as Patch).set.getValue("title") },
        )
        assertEquals("C", titleOf(id))
    }

    @Test
    fun `body is compared by the hash of the text shown, and null when there was none`() {
        val withBody = cached(title = "A", body = "abc")
        val withoutBody = cached(title = "Z")

        edit(withBody, mapOf("body" to JsonPrimitive("abcd")))
        edit(withoutBody, mapOf("body" to JsonPrimitive("new")))

        assertEquals(
            listOf(Seen.TextHash("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), Seen.TextHash(null)),
            sent().map { (it as Patch).set.getValue("body").seen },
        )
    }

    @Test
    fun `a value already shown is not written again`() {
        val id = cached(title = "A")

        edit(id, mapOf("title" to JsonPrimitive("A")))

        assertEquals(emptyList<Mutation>(), sent())
    }

    @Test
    fun `a number keeps its digits from the cache into from`() {
        val id = UUID.randomUUID().toString()
        db.cache().put(CachedRow("item", id, 1, """{"fields":{"credits":$CREDITS},"id":"$id","kind":"course","rev":1,"schema_version":1,"title":"A"}"""))

        edit(id, mapOf("fields.credits" to JsonPrimitive(3)))

        val body = db.outbox().all().single().body
        assertTrue(body, body.contains(""""from":$CREDITS"""))
    }

    @Test
    fun `text is stored NFC`() {
        val decomposed = Normalizer.normalize("자료구조", Normalizer.Form.NFD)
        val id = cached(title = "A")

        items.create(ItemData(kind = ItemKind.NOTE, title = decomposed, fields = JsonObject(emptyMap())))
        edit(id, mapOf("title" to JsonPrimitive(decomposed)))

        val (create, patch) = sent()
        assertEquals("자료구조", (create as CreateItem).data.title)
        assertEquals(JsonPrimitive("자료구조"), (patch as Patch).set.getValue("title").to)
    }

    @Test
    fun `a deleted item leaves at once and stays in the trash`() {
        val id = cached(title = "A")

        items.delete(ref(id))

        assertEquals(emptyList<UserData.ItemView>(), shown())
        assertEquals(listOf(Delete(db.outbox().all().single().mutationId, MutableEntity.ITEM, id)), sent())
        assertTrue(runBlocking { items.observeItem(id).first() }.trashed)
    }

    @Test
    fun `what is not shown cannot be patched or deleted`() {
        val missing = ref(UUID.randomUUID().toString())

        assertThrows(IllegalArgumentException::class.java) { items.patch(missing, UserData.Drawn(mapOf("title" to JsonPrimitive("A")))) { mapOf("title" to JsonPrimitive("B")) } }
        assertThrows(IllegalArgumentException::class.java) { items.delete(missing) }
        assertEquals(emptyList<Mutation>(), sent())
    }

    @Test
    fun `a value that is no JSON is refused and nothing is written`() {
        val id = cached(title = "A")
        val values = listOf(
            JsonPrimitive(Double.NaN),
            JsonPrimitive(Double.POSITIVE_INFINITY),
            JsonUnquotedLiteral("1E+400"),
            JsonUnquotedLiteral("9".repeat(4301)),
            JsonUnquotedLiteral("TRUE"),
        )
        for (value in values) {
            assertThrows(value.content, IllegalArgumentException::class.java) {
                edit(id, mapOf("fields.credits" to value))
            }
            val fields = JsonObject(mapOf("credits" to value))
            assertThrows(value.content, IllegalArgumentException::class.java) {
                items.create(ItemData(kind = ItemKind.COURSE, title = "B", fields = fields))
            }
        }
        assertEquals(emptyList<Mutation>(), sent())
    }

    @Test
    fun `find-or-create finds an item shown, and creates only when none matches`() {
        val hubs = cached(title = "A")
        assertEquals(hubs, items.findOrCreate(course("B")) { it.title == "A" })

        val created = items.findOrCreate(course("B")) { it.title == "B" }
        assertEquals(created, items.findOrCreate(course("B")) { it.title == "B" })

        assertEquals(listOf(created), sent().map { (it as CreateItem).id })
        assertEquals(setOf(hubs, created), shown().map { it.id }.toSet())
    }

    @Test
    fun `find-or-create passes over a deleted item`() {
        val gone = cached(title = "A", deletedAt = Instant.parse("2026-03-01T00:00:00.000Z"))
        val deleted = items.create(course("A"))
        items.delete(ref(deleted))

        val found = items.findOrCreate(course("A")) { it.title == "A" }

        assertTrue(found != gone && found != deleted)
        assertEquals(listOf(found), shown().map { it.id })
    }

    @Test
    fun `items lists what is shown now`() {
        val hubs = cached(title = "A")
        items.create(course("B"))
        edit(hubs, mapOf("title" to JsonPrimitive("C")))

        assertEquals(shown(), items.items())
        assertEquals(setOf("B", "C"), items.items().map { it.title }.toSet())
    }

    @Test
    fun `the write hook runs once for each write, after it is stored`() {
        val stored = mutableListOf<Int>()
        val items = UserData(db) { stored += db.outbox().all().size }

        val id = items.create(course("A"))
        edit(id, mapOf("title" to JsonPrimitive("A")), items)
        edit(id, mapOf("title" to JsonPrimitive("B")), items)
        items.findOrCreate(course("C")) { it.title == "B" }
        items.findOrCreate(course("C")) { it.title == "C" }
        items.delete(ref(id))

        assertEquals(listOf(1, 2, 3, 4), stored)
    }

    /** What an edit of an x-text column goes over is named by its hash (E11). */
    @Test
    fun `a second edit of a body made on one drawing goes over the first`() {
        val id = cached("A", body = "abc")
        val drawn = UserData.Drawn(mapOf("body" to JsonPrimitive("abc")), items.item(id)!!.mark)

        items.patch(ref(id), drawn) { mapOf("body" to JsonPrimitive("abcd")) }
        items.patch(ref(id), drawn) { mapOf("body" to JsonPrimitive("abcde")) }

        assertEquals(
            listOf("abc", "abcd").map { Seen.TextHash(textHash(it)) },
            sent().map { (it as Patch).set.getValue("body").seen },
        )
    }

    /** An edit of the Item [id] on a screen that shows it as it is now, [data] storing it. */
    private fun edit(id: String, changes: Map<String, JsonElement>, data: UserData = items) {
        val view = data.item(id)!!
        data.patch(ref(id), UserData.Drawn(changes.keys.associateWith { ItemEdits.valueOf(view.row, it) }, view.mark)) { changes }
    }

    private fun drawn(id: String): UserData.Drawn = items.item(id)!!.let { UserData.Drawn(mapOf("title" to it.row.getValue("title")), it.mark) }

    private fun course(title: String) = ItemData(kind = ItemKind.COURSE, title = title, fields = JsonObject(emptyMap()))

    private fun ref(id: String) = EntityRef(MutableEntity.ITEM, id)

    private fun shown(): List<UserData.ItemView> = runBlocking { items.observeItems().first() }

    private fun titleOf(id: String): String = shown().single { it.id == id }.title

    private fun sent(): List<Mutation> = db.applied()

    private fun cached(title: String, body: String? = null, fields: ItemFields? = null, deletedAt: Instant? = null): String {
        val id = UUID.randomUUID().toString()
        db.hold(item(id, title, body, fields, deletedAt))
        return id
    }

    private fun item(
        id: String,
        title: String,
        body: String? = null,
        fields: ItemFields? = null,
        deletedAt: Instant? = null,
    ): String = wireJson.encodeToString(
        Item.serializer(),
        Item(
            id = id,
            kind = ItemKind.COURSE,
            schemaVersion = 1,
            title = title,
            body = body,
            fields = fields?.toJson() ?: JsonObject(emptyMap()),
            rev = 1,
            deletedAt = deletedAt,
        ),
    )

    private companion object {
        const val NOTE = "0f8fad5b-d9cb-469f-a165-70867728950e"
        val BLOCK = "ab".repeat(32)
        const val CREDITS = "2.50000000000000000001"
    }
}
