package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.agenda.ItemEdits
import campuslife.wire.CaptureCommit
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.CommitCapture
import campuslife.wire.CourseFields
import campuslife.wire.CreateItem
import campuslife.wire.Delete
import campuslife.wire.EntityName
import campuslife.wire.Item
import campuslife.wire.ItemData
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Mutation
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Patch
import campuslife.wire.RejectReason
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import campuslife.wire.textHash
import campuslife.wire.wireJson
import java.io.File
import java.text.Normalizer
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UserDataTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = Clock.fixed(Instant.parse("2026-03-02T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var db: CampusLifeDatabase
    private lateinit var items: UserData
    private lateinit var sync: SyncStore
    private var rev = 0L

    @Before
    fun open() {
        reopen()
        db.syncMeta().put(SyncMeta(hubId = HUB, epoch = EPOCH, cursor = 0))
    }

    @After
    fun close() = db.close()

    /** Closes the store and opens it again on the same file, as a new process would after the old one died. */
    private fun reopen() {
        if (::db.isInitialized) db.close()
        db = Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path)
            .allowMainThreadQueries()
            .build()
        items = UserData(db)
        sync = SyncStore(db, BlobFiles(File(folder.root, "blobs")), clock, HubCopies(folder.newFolder(), clock))
    }

    @Test
    fun `a created item shows at once, pending, and goes out as a create`() {
        val fields = CourseFields(room = "공학관 301").toJson()
        val id = items.create(ItemData(kind = ItemKind.COURSE, title = "자료구조", fields = fields))

        val shown = shown().single()
        assertEquals(id to "자료구조", shown.id to shown.title)
        assertEquals(true, shown.pending)
        assertEquals(CourseFields(room = "공학관 301"), shown.typedFields())
        val create = sent().single() as CreateItem
        assertEquals(id, create.id)
        assertEquals(ItemData(kind = ItemKind.COURSE, title = "자료구조", fields = fields), create.data)
    }

    /** #117 decision 7: a repeat's Items are queued in one local transaction, all or none, and replanned once. */
    @Test
    fun `createAll queues every Item in one transaction, in order, and reports one write`() {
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
    fun `createAll with one Item refused queues none of them and reports no write`() {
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

    @Test
    fun `an applied create shows until the pull that brings the Hub's row`() {
        val id = items.create(ItemData(kind = ItemKind.COURSE, title = "자료구조", fields = JsonObject(emptyMap())))
        answer(MutationOutcome.APPLIED)

        assertEquals(listOf("자료구조" to false), shown().map { it.title to it.pending })

        pull(item(id, title = "자료구조 1분반"))

        assertEquals(listOf("자료구조 1분반" to false), shown().map { it.title to it.pending })
    }

    @Test
    fun `an applied patch shows until the next pull finishes, then the Hub's row shows`() {
        val id = cached(title = "A")
        edit(id, mapOf("title" to JsonPrimitive("B")))
        answer(MutationOutcome.APPLIED)

        sync.beginPull()
        sync.applyPage(page(item(id, title = "C"), hasMore = true))
        assertEquals("B", titleOf(id))

        sync.applyPage(page(hasMore = false))
        assertEquals("C", titleOf(id))
    }

    @Test
    fun `a patch applied after a pull began stays shown through that pull and leaves with the next`() {
        val id = cached(title = "A")
        sync.beginPull()
        edit(id, mapOf("title" to JsonPrimitive("B")))
        answer(MutationOutcome.APPLIED)

        sync.applyPage(page(hasMore = false))
        assertEquals("B", titleOf(id))

        pull()
        assertEquals("A", titleOf(id))
    }

    @Test
    fun `a pull cut short by a crash finishes with the next one`() {
        val id = cached(title = "A")
        edit(id, mapOf("title" to JsonPrimitive("B")))
        answer(MutationOutcome.APPLIED)
        sync.beginPull()
        sync.applyPage(page(item(id, title = "C"), hasMore = true))

        reopen()

        assertEquals("B", titleOf(id))
        pull()
        assertEquals("C", titleOf(id))
    }

    @Test
    fun `a conflict takes the patch off at once and the Hub's row shows`() {
        val id = cached(title = "A")
        edit(id, mapOf("title" to JsonPrimitive("B")))
        val mutationId = sync.nextBatch().single().mutationId

        sync.onResults(
            listOf(
                MutationResult(
                    mutationId,
                    MutationOutcome.CONFLICT,
                    appliedFields = emptyList(),
                    conflictedFields = listOf("title"),
                    conflictRecordIds = listOf("9d8e7f6a-5b4c-4d3e-8f2a-1b0c9d8e7f6a"),
                ),
            ),
        )

        assertEquals(listOf("A" to false), shown().map { it.title to it.pending })
        assertEquals(emptyList<Mutation>(), sent())
    }

    @Test
    fun `a conflict keeps the keys the Hub wrote until the next pull and shows the Hub's row for the rest`() {
        val id = cached(title = "A", fields = CourseFields(room = "1"))
        edit(id, mapOf("title" to JsonPrimitive("B"), "fields.room" to JsonPrimitive("2")))
        val mutationId = sync.nextBatch().single().mutationId

        sync.onResults(
            listOf(
                MutationResult(
                    mutationId,
                    MutationOutcome.CONFLICT,
                    appliedFields = listOf("title"),
                    conflictedFields = listOf("fields.room"),
                ),
            ),
        )

        val shown = shown().single()
        assertEquals(Triple("B", CourseFields(room = "1"), false), Triple(shown.title, shown.typedFields(), shown.pending))

        edit(id, mapOf("title" to JsonPrimitive("C")))
        assertEquals(mapOf("title" to SetEntry(Seen.Value(JsonPrimitive("B")), JsonPrimitive("C"))), (sent().single() as Patch).set)
        answer(MutationOutcome.APPLIED)

        pull(item(id, title = "D", fields = CourseFields(room = "3")))

        val pulled = shown().single()
        assertEquals("D" to CourseFields(room = "3"), pulled.title to pulled.typedFields())
    }

    @Test
    fun `a rejected patch comes off what is shown`() {
        val id = cached(title = "A")
        edit(id, mapOf("title" to JsonPrimitive("B")))

        answer(MutationOutcome.REJECTED, RejectReason.OWNER)

        assertEquals("A", titleOf(id))
        assertEquals(emptyList<Mutation>(), sent())
    }

    @Test
    fun `a patch sends what was shown as from`() {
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
        rev += 1
        val card = Item(id = id, kind = ItemKind.FLASHCARD, schemaVersion = 1, title = "스택은?", fields = fields, rev = rev)
        pull(Change(EntityName.ITEM, id, rev, false, wireJson.encodeToJsonElement(Item.serializer(), card).jsonObject))

        edit(id, mapOf("title" to JsonPrimitive("큐는?")))

        assertEquals(setOf("title"), (sent().single() as Patch).set.keys)
        assertEquals("큐는?" to fields as JsonElement?, shown().single().let { it.title to it.row["fields"] })
    }

    @Test
    fun `a patch made before the one before it is answered compares with that one`() {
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
    fun `body goes out as the hash of the text shown, and null when there was none`() {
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
    fun `a value already shown is not sent again`() {
        val id = cached(title = "A")

        edit(id, mapOf("title" to JsonPrimitive("A")))

        assertEquals(emptyList<Mutation>(), sent())
        assertEquals(false, shown().single().pending)
    }

    @Test
    fun `a number keeps its digits from the cache into from`() {
        val id = UUID.randomUUID().toString()
        val data = """{"id":"$id","kind":"course","schema_version":1,"title":"A","fields":{"credits":$CREDITS},"rev":1}"""
        pull(wireJson.decodeFromString(Change.serializer(), """{"entity":"item","id":"$id","rev":1,"deleted":false,"data":$data}"""))

        edit(id, mapOf("fields.credits" to JsonPrimitive(3)))

        val body = sync.nextBatch().single().body
        assertTrue(body, body.contains(""""from":$CREDITS"""))
    }

    @Test
    fun `text goes out NFC`() {
        val decomposed = Normalizer.normalize("자료구조", Normalizer.Form.NFD)
        val id = cached(title = "A")

        items.create(ItemData(kind = ItemKind.NOTE, title = decomposed, fields = JsonObject(emptyMap())))
        edit(id, mapOf("title" to JsonPrimitive(decomposed)))

        val (create, patch) = sent()
        assertEquals("자료구조", (create as CreateItem).data.title)
        assertEquals(JsonPrimitive("자료구조"), (patch as Patch).set.getValue("title").to)
    }

    @Test
    fun `a deleted item leaves at once and an item the Hub soft-deleted is not shown`() {
        val id = cached(title = "A")
        cached(title = "B", deletedAt = Instant.parse("2026-03-01T09:00:00Z"))

        items.delete(ref(id))

        assertEquals(emptyList<UserData.ItemView>(), shown())
        assertEquals(listOf(Delete(sync.nextBatch().single().mutationId, MutableEntity.ITEM, id)), sent())
    }

    @Test
    fun `what is not shown cannot be patched or deleted`() {
        val missing = ref(UUID.randomUUID().toString())

        assertThrows(IllegalArgumentException::class.java) { items.patch(missing, UserData.Drawn(mapOf("title" to JsonPrimitive("A")))) { mapOf("title" to JsonPrimitive("B")) } }
        assertThrows(IllegalArgumentException::class.java) { items.delete(missing) }
        assertEquals(emptyList<Mutation>(), sent())
    }

    @Test
    fun `the feed keeps the rows of entities this version does not read, removes tombstones and moves the cursor`() {
        val id = cached(title = "A")
        val record = JsonObject(mapOf("id" to JsonPrimitive(RECORD), "note" to JsonPrimitive("2.50")))

        sync.beginPull()
        sync.applyPage(
            ChangesPage(
                hubId = HUB,
                epoch = EPOCH,
                changes = listOf(
                    Change(EntityName("conflict_record"), RECORD, 41, false, record),
                    Change(EntityName.ITEM, id, 42, true),
                ),
                nextSince = 42,
                hasMore = false,
            ),
        )

        assertEquals(emptyList<UserData.ItemView>(), shown())
        assertEquals(42L, db.syncMeta().get()?.cursor)
        assertEquals(CachedRow("conflict_record", RECORD, 41, record.toString()), db.cache().get("conflict_record", RECORD))
    }

    @Test
    fun `a value the Hub cannot read as JSON is refused and nothing goes out`() {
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
    fun `a page before the Hub is known is refused`() {
        val fresh = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        try {
            val store = SyncStore(fresh, BlobFiles(File(folder.root, "other")), clock, HubCopies(folder.newFolder(), clock))
            assertThrows(IllegalStateException::class.java) { store.applyPage(page(hasMore = false)) }
        } finally {
            fresh.close()
        }
    }

    @Test
    fun `find-or-create finds an item shown, a pending create among them, and creates only when none matches`() {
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
    fun `the write hook runs once for each Mutation queued, after it is queued`() {
        val queued = mutableListOf<Int>()
        items = UserData(db) { queued += sync.nextBatch().size }

        val id = items.create(course("A"))
        edit(id, mapOf("title" to JsonPrimitive("A")))
        edit(id, mapOf("title" to JsonPrimitive("B")))
        items.findOrCreate(course("C")) { it.title == "B" }
        items.findOrCreate(course("C")) { it.title == "C" }
        items.delete(ref(id))

        assertEquals(listOf(1, 2, 3, 4), queued)
    }

    /**
     * A capture.commit that waits can be put anew in its row under another id, once a Hub had taken it (#218). An edit reads
     * the patches of its own Item alone (#239), so it goes over the same write before and after, were the ids the same.
     */
    @Test
    fun `an edit goes over its Item's own writes, whatever becomes of a commit that waits among them`() {
        val id = cached("A")
        val drawn = drawn(id)
        items.patch(ref(id), drawn) { mapOf("title" to JsonPrimitive("B")) }
        val capture = CaptureCommit(id, Instant.parse("2026-03-02T01:00:00Z"), Origin(OriginType.CAMERA), links = emptyList(), attachments = emptyList())
        val taken = "1b4e28ba-2fa1-41d2-883f-0016d3cca427"
        db.enqueue(CommitCapture(taken, capture), TransferState.PENDING)
        db.outbox().decided(db.outbox().byMutationId(taken)!!.seq, TransferState.PENDING.column, "{", 1)

        db.replaceCommit(db.outbox().byMutationId(taken)!!, emptySet(), TransferState.PENDING)
        items.patch(ref(id), drawn) { mapOf("title" to JsonPrimitive("C")) }

        assertEquals(SetEntry(Seen.Value(JsonPrimitive("B")), JsonPrimitive("C")), (sent().last() as Patch).set["title"])
        assertEquals(3, sent().size)
        assertEquals(null, db.outbox().byMutationId(taken))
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

    private fun sent(): List<Mutation> = sync.nextBatch().map { wireJson.decodeFromString(MutationSerializer, it.body) }

    private fun answer(outcome: MutationOutcome, reason: RejectReason? = null) {
        val mutationId = sync.nextBatch().last().mutationId
        sync.onResults(listOf(MutationResult(mutationId, outcome, reason = reason)))
    }

    private fun cached(title: String, body: String? = null, fields: ItemFields? = null, deletedAt: Instant? = null): String {
        val id = UUID.randomUUID().toString()
        pull(item(id, title, body, fields, deletedAt))
        return id
    }

    private fun item(
        id: String,
        title: String,
        body: String? = null,
        fields: ItemFields? = null,
        deletedAt: Instant? = null,
    ): Change {
        rev += 1
        val row = Item(
            id = id,
            kind = ItemKind.COURSE,
            schemaVersion = 1,
            title = title,
            body = body,
            fields = fields?.toJson() ?: JsonObject(emptyMap()),
            rev = rev,
            deletedAt = deletedAt,
        )
        return Change(EntityName.ITEM, id, rev, false, wireJson.encodeToJsonElement(Item.serializer(), row).jsonObject)
    }

    private fun page(vararg changes: Change, hasMore: Boolean) =
        ChangesPage(hubId = HUB, epoch = EPOCH, changes = changes.toList(), nextSince = rev, hasMore = hasMore)

    private fun pull(vararg changes: Change) {
        sync.beginPull()
        sync.applyPage(page(*changes, hasMore = false))
    }

    private companion object {
        const val HUB = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val NOTE = "0f8fad5b-d9cb-469f-a165-70867728950e"
        val BLOCK = "ab".repeat(32)
        const val EPOCH = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
        const val CREDITS = "2.50000000000000000001"
        const val RECORD = "5f0c2b1a-8d3e-4f6a-9b7c-2e1d0a9f8b7c"
    }
}
