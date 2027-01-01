package campuslife.owner

import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NOTE = "10000000-0000-4000-8000-000000000001"
private const val OTHER_NOTE = "10000000-0000-4000-8000-000000000002"
private const val THIRD_NOTE = "10000000-0000-4000-8000-000000000003"
private const val CAPTURE = "c0000000-0000-4000-8000-000000000001"
private const val PHOTO = "a0000000-0000-4000-8000-000000000001"
private const val OTHER_PHOTO = "a0000000-0000-4000-8000-000000000002"
private const val TAG = "70000000-0000-4000-8000-000000000001"
private const val PHONE = "d0000000-0000-4000-8000-000000000001"
private const val SECRET = "지울 글"

private fun m(number: Int) = "f0000000-0000-4000-8000-%012d".format(number)

/** What a vector does not show: the transactions, what is refused before any, and what the Outbox is given to keep (D50). */
class OwnerTest {
    private val blob = "a1".repeat(32)
    private val otherBlob = "a2".repeat(32)
    private val held = mutableSetOf(blob, otherBlob)
    private val store = MemoryStore()
    private val owner = Owner(store, { Instant.parse("2026-03-02T01:00:00Z") }, held::contains)

    private fun apply(vararg mutations: String): List<JsonObject> = owner.apply(mutations.toList(), PHONE).map { Json.parseToJsonElement(it).jsonObject }

    private fun applied(vararg mutations: String) = apply(*mutations).forEach { assertEquals("$it", "applied", it.said("result")) }

    private fun JsonObject.said(member: String): String? = this[member]?.jsonPrimitive?.content

    private fun note(number: Int, id: String, title: String = SECRET) =
        """{"mutation_id":"${m(number)}","op":"create","entity":"item","id":"$id","data":{"kind":"note","title":"$title",
            "fields":{"refs":[{"key":"p","locators":[{"v":1,"kind":"document","blob":"$blob"}]}]}}}"""

    private fun rename(number: Int, id: String, from: String, to: String, entity: String = "item", key: String = "title") =
        """{"mutation_id":"${m(number)}","op":"patch","entity":"$entity","id":"$id","set":{"$key":{"from":"$from","to":"$to"}}}"""

    private fun delete(number: Int, entity: String, id: String) = """{"mutation_id":"${m(number)}","op":"delete","entity":"$entity","id":"$id"}"""

    private fun commit(number: Int, vararg photos: Pair<String, String>) =
        """{"mutation_id":"${m(number)}","op":"capture.commit","capture":{"id":"$CAPTURE","created_at":"2026-03-02T00:00:00.000Z","origin":{"type":"share"},
            "user_note":"남는 메모","links":[],"attachments":[${photos.joinToString { (id, blob) ->
            """{"id":"$id","blob_sha256":"$blob","role":"photo","original_filename":"$SECRET.jpg","cloud_policy":"local_only"}"""
        }}]}}"""

    private fun resolve(number: Int, record: Int, entity: String, set: String) =
        """{"mutation_id":"${m(number)}","op":"conflict.resolve","conflict_record_id":"${m(record)}","entity":"$entity","set":$set}"""

    private fun body(number: Int): String = store.state().answered.single { it.mutationId == m(number) }.body

    private fun assertNothingLeftOf(text: String) {
        val state = store.state()
        assertFalse("$state", text in "${state.rows}${state.answered.map { it.body + it.result }}")
        assertEquals(emptyList<String>(), contentOfWhatIsGone(state))
    }

    // Transactions

    @Test
    fun `each Mutation has a transaction of its own, and none begins after a retry`() {
        held -= otherBlob

        val results = apply(note(1, NOTE), commit(2, PHOTO to otherBlob), note(3, OTHER_NOTE))

        assertEquals(listOf("applied", "retry", "not_attempted"), results.map { it.said("result") })
        assertEquals(listOf(true, true), store.transactions)
        assertEquals("a retry is no answer", listOf(m(1)), store.state().answered.map { it.mutationId })
    }

    @Test
    fun `a batch with what cannot be answered is refused whole, before anything is written`() {
        val unreadable = listOf(
            "[]", "null", "{", "", """{"op":"create"}""", """{"mutation_id":7,"op":"create"}""", """{"mutation_id":"a","op":"create"}""",
            """{"mutation_id":"${m(2).uppercase()}","op":"create"}""",
        )
        for (each in unreadable) assertThrows(each, UnreadableMutation::class.java) { apply(note(1, NOTE), each) }
        for (op in listOf("suggestion.accept", "suggestion.dismiss", "layer.save", "layer.adopt", "layer.resolve")) {
            assertThrows(op, UnsupportedOp::class.java) { apply(note(1, NOTE), """{"mutation_id":"${m(2)}","op":"$op"}""") }
        }

        assertEquals(emptyList<Boolean>(), store.transactions)
        assertEquals(MemoryStore().state(), store.state())
    }

    @Test
    fun `work that fails halfway leaves nothing`() {
        applied(note(1, NOTE))
        val before = store.state()
        val failing = Owner(store, { Instant.parse("2026-03-02T01:00:00Z") }, { error("the disk is gone") })

        assertThrows(IllegalStateException::class.java) { failing.purge(blob) }
        assertThrows(IllegalStateException::class.java) { failing.apply(listOf(commit(2, PHOTO to blob)), PHONE) }

        assertEquals(before, store.state())
    }

    @Test
    fun `what was applied before the batch was broken off stays, and says duplicate when it is sent again`() {
        val batch = listOf(note(1, NOTE), note(2, OTHER_NOTE), commit(3, PHOTO to blob))
        val failing = Owner(store, { Instant.parse("2026-03-02T01:00:00Z") }, { error("the disk is gone") })

        assertThrows(IllegalStateException::class.java) { failing.apply(batch, PHONE) }

        assertEquals(listOf(m(1), m(2)), store.state().answered.map { it.mutationId })
        assertEquals(listOf("duplicate", "duplicate", "applied"), apply(*batch.toTypedArray()).map { it.said("result") })
    }

    @Test
    fun `an answered Mutation is kept as it was sent, with the row it writes`() {
        val sent = note(1, NOTE)
        applied(sent, commit(2, PHOTO to blob))
        apply("""{"mutation_id":"${m(3)}","op":"later"}""", resolve(4, 9, "item", """{"title":{"from":"a","to":"b"}}"""))

        val answered = store.state().answered

        assertEquals(sent, answered.first().body)
        assertEquals(
            listOf(listOf("create", "item", NOTE), listOf("capture.commit", "capture", CAPTURE), listOf("later", "", ""), listOf("conflict.resolve", "conflict_record", m(9))),
            answered.map { listOf(it.op, it.entity, it.entityId) },
        )
        assertEquals("schema", Json.parseToJsonElement(answered[2].result).jsonObject.said("reason"))
    }

    // What the Outbox keeps of what is gone (D50)

    @Test
    fun `a purge takes the content of what goes out of the Outbox, and every answer stays`() {
        val mutations = arrayOf(note(1, NOTE), rename(2, NOTE, SECRET, "$SECRET 둘"), note(3, OTHER_NOTE, "남는 글"), commit(4, PHOTO to blob))
        applied(*mutations)
        assertEquals("conflict", apply(rename(5, NOTE, "다른 글", "$SECRET 셋")).single().said("result"))
        applied(resolve(6, 5, "item", """{"title":{"from":"$SECRET 둘","to":"$SECRET 넷"}}"""))
        val results = store.state().answered.map { it.result }

        assertTrue(owner.purge(blob, setOf(NOTE)) is Purge.Purged)

        assertNothingLeftOf(SECRET)
        assertEquals(note(3, OTHER_NOTE, "남는 글"), body(3))
        assertEquals(results, store.state().answered.map { it.result })
        assertEquals(listOf("duplicate", "duplicate"), apply(mutations[0], mutations[3]).map { it.said("result") })
        assertNothingLeftOf(SECRET)
    }

    /** What a client sends has no detected_mime, and the row has what the owner found of each file (HARNESS.md). */
    @Test
    fun `the row of an Attachment says the type its owner found, and none where it found none`() {
        val asked = mutableListOf<Triple<String, String?, String?>>()
        val typing = Owner(store, { Instant.parse("2026-03-02T01:00:00Z") }, held::contains) { sha256, name, declared ->
            asked += Triple(sha256, name, declared)
            "application/pdf".takeIf { sha256 == blob }
        }

        typing.apply(listOf(commit(1, PHOTO to blob, OTHER_PHOTO to otherBlob)), PHONE)

        val rows = store.state().rows.filter { it.ref.entity == Entity.ATTACHMENT }.associate { it.ref.id to Json.parseToJsonElement(it.data).jsonObject }
        assertEquals("application/pdf", rows.getValue(PHOTO).said("detected_mime"))
        assertFalse("detected_mime" in rows.getValue(OTHER_PHOTO))
        assertEquals(listOf(blob, otherBlob).map { Triple(it, "$SECRET.jpg", null) }, asked)
    }

    @Test
    fun `a capture commit loses all of its content when one of its files goes`() {
        applied(commit(1, PHOTO to blob, OTHER_PHOTO to otherBlob))

        owner.purge(blob)

        assertFalse(SECRET in body(1))
        assertEquals("the Capture and the other file stay", listOf("capture:$CAPTURE", "attachment:$OTHER_PHOTO"), store.state().rows.map { "${it.ref}" })
    }

    /** Whatever the answer, and whatever the entity the Mutation says the id is of. */
    @Test
    fun `what is answered after the purge is stored without content from the start`() {
        applied(note(1, NOTE), commit(2, PHOTO to blob))
        assertEquals("conflict", apply(rename(3, NOTE, "다른 글", "$SECRET 영")).single().said("result"))
        owner.purge(blob, setOf(NOTE))

        val late = apply(
            rename(10, NOTE, SECRET, "$SECRET 둘"),
            note(11, NOTE, "$SECRET 셋"),
            rename(12, PHOTO, "local_only", "blocked", entity = "attachment", key = "cloud_policy"),
            commit(13, PHOTO to blob, OTHER_PHOTO to otherBlob),
            resolve(14, 3, "item", """{"title":{"from":"$SECRET","to":"$SECRET 넷"}}"""),
            rename(15, NOTE, SECRET, SECRET, entity = "tag", key = "name"),
            """{"mutation_id":"${m(16)}","op":"patch","entity":"item","id":"$NOTE","set":"$SECRET"}""",
        )

        assertEquals(listOf("deleted", "id_reuse", "deleted", "id_reuse", "deleted", "deleted", "schema"), late.map { it.said("reason") })
        for (number in 10..16) assertFalse(body(number), listOf("data", "set", "capture").any { "\"$it\":" in body(number) })
    }

    /** The tag's own create stays, as it is content of no Item, Capture or Attachment; what a conflict kept of it goes. */
    @Test
    fun `an answer to a conflict loses its content with the row the conflict was on`() {
        applied("""{"mutation_id":"${m(1)}","op":"create","entity":"tag","id":"$TAG","data":{"name":"이름","color":"#00ff00"}}""")
        assertEquals("conflict", apply(rename(2, TAG, "아님", "보낸 이름", entity = "tag", key = "name")).single().said("result"))
        applied(resolve(3, 2, "tag", """{"name":{"from":"이름","to":"$SECRET"}}"""))

        applied(delete(4, "tag", TAG))

        assertEquals("""{"conflict_record_id":"${m(2)}","entity":"tag","mutation_id":"${m(3)}","op":"conflict.resolve"}""", body(3))
        assertTrue("이름" in body(1))
        apply(resolve(5, 2, "tag", """{"name":{"from":"이름","to":"$SECRET"}}"""))
        assertFalse(SECRET in body(5))
    }

    @Test
    fun `an Item in the trash keeps its content everywhere, as it may come back`() {
        applied(note(1, NOTE), delete(2, "item", NOTE))

        assertTrue(SECRET in body(1))
    }

    // The end of the thirty days in the trash

    private val monthLater = Owner(store, { Instant.parse("2026-04-02T00:00:00Z") }, held::contains)

    @Test
    fun `an Item that leaves the trash takes its content out of the Outbox, and what was sent for it in a conflict`() {
        applied(note(1, NOTE), note(2, OTHER_NOTE, "남는 글"))
        assertEquals("conflict", apply(rename(3, NOTE, "다른 글", "$SECRET 둘")).single().said("result"))
        applied(resolve(4, 3, "item", """{"title":{"from":"$SECRET","to":"$SECRET 셋"}}"""), delete(5, "item", NOTE))

        assertEquals(listOf(NOTE), monthLater.expireTrash(writtenUpTo = Long.MAX_VALUE))

        assertNothingLeftOf(SECRET)
        assertTrue("남는 글" in body(2))
        assertEquals("duplicate", apply(note(1, NOTE)).single().said("result"))
    }

    /** The clock may have been wrong when it says that a month is over; the rev is what the caller goes by. */
    @Test
    fun `an Item written after the rev the caller names stays, whatever the clock says`() {
        applied(note(1, NOTE), note(2, OTHER_NOTE), delete(3, "item", OTHER_NOTE), delete(4, "item", NOTE))

        assertEquals(emptyList<String>(), monthLater.expireTrash(writtenUpTo = 2))
        assertEquals(listOf(OTHER_NOTE), monthLater.expireTrash(writtenUpTo = 3))
        assertEquals(listOf(NOTE), monthLater.expireTrash(writtenUpTo = 4))
    }

    /** One restored while the trash is looked at is judged again as its turn comes. */
    @Test
    fun `each Item goes in a transaction of its own, which judges it`() {
        applied(note(1, NOTE), note(2, OTHER_NOTE), delete(3, "item", NOTE), delete(4, "item", OTHER_NOTE))
        var begun = 0
        val meddled = object : OwnerStore {
            override fun <R> transaction(work: (OwnerTables) -> R): R {
                if (++begun == 3) applied("""{"mutation_id":"${m(5)}","op":"restore","entity":"item","id":"$OTHER_NOTE"}""")
                return store.transaction(work)
            }
        }

        assertEquals(listOf(NOTE), Owner(meddled, { Instant.parse("2026-04-02T00:00:00Z") }, held::contains).expireTrash(writtenUpTo = Long.MAX_VALUE))

        assertEquals("a look, and one for each Item", 3, begun)
        assertEquals(listOf("item:$OTHER_NOTE"), store.state().rows.map { "${it.ref}" })
    }

    /** The user deleted them for good a moment after: what a [monthLater] would do is done now, for all of them or none. */
    @Test
    fun `what the user lets go of leaves the trash in one transaction, and its words the Outbox`() {
        applied(note(1, NOTE), note(2, OTHER_NOTE, "남는 글"), note(3, THIRD_NOTE), delete(4, "item", NOTE), delete(5, "item", THIRD_NOTE))
        val before = store.transactions.size

        assertEquals(listOf(NOTE, THIRD_NOTE), owner.letGo(setOf(THIRD_NOTE, OTHER_NOTE, NOTE)))

        assertEquals(1, store.transactions.size - before)
        assertNothingLeftOf(SECRET)
        assertTrue("남는 글" in body(2))
    }

    // Purge

    @Test
    fun `a purge names the file for a Blob no row names, and has the transfer tables forget it`() {
        applied(commit(1, PHOTO to blob, OTHER_PHOTO to otherBlob))

        assertEquals(Purge.Purged(listOf(blob)), owner.purge(blob))

        assertEquals(listOf(blob), store.forgottenBlobs)
        assertTrue(store.state().rows.none { blob in it.data })
        held -= blob
        assertEquals(Purge.Refused(Purge.Why.NOTHING_HELD), owner.purge(blob))
        assertEquals(listOf(blob), store.forgottenBlobs)
    }

    /** A card can have hundreds of recalls, and none of them has anything in the Outbox to lose. */
    @Test
    fun `the Outbox is looked through for the card a purge takes, not for each of its recalls`() {
        val looked = mutableListOf<String>()
        val watched = object : OwnerStore {
            override fun <R> transaction(work: (OwnerTables) -> R): R = store.transaction { tables ->
                work(object : OwnerTables by tables {
                    override fun answeredHolding(id: String) = tables.answeredHolding(id).also { looked += id }
                })
            }
        }
        applied(note(1, NOTE).replace(""""kind":"note"""", """"kind":"flashcard""""), commit(2, PHOTO to blob))
        val recall = "e0000000-0000-4000-8000-000000000001"
        applied("""{"mutation_id":"${m(3)}","op":"create","entity":"recall","id":"$recall","data":{"item_id":"$NOTE","rating":"good","at":"2026-03-02T00:00:00.000Z"}}""")

        assertEquals(Purge.Purged(listOf(blob)), Owner(watched, { Instant.parse("2026-03-02T01:00:00Z") }, held::contains).purge(blob, setOf(NOTE)))

        assertTrue(store.state().tombstones.any { it.ref.id == recall })
        assertEquals(setOf(NOTE, PHOTO), looked.toSet())
    }

    @Test
    fun `an Item that was not written from the Blob is not taken by its purge`() {
        applied(commit(1, PHOTO to blob, OTHER_PHOTO to otherBlob), note(2, NOTE))
        val before = store.state()

        assertEquals(Purge.Refused(Purge.Why.ITEM_NOT_REACHED), owner.purge(otherBlob, setOf(NOTE)))

        assertEquals(before, store.state())
    }

    /** The Hub takes these rows with the Blob; here neither goes until the owner can write them (#315, #316). */
    @Test
    fun `no file is named while an Artifact or a layer names the Blob`() {
        for ((entity, data) in listOf(Entity.ARTIFACT to """{"content_sha256":"$blob"}""", Entity.ANNOTATION_LAYER to """{"target_blob_sha256":"$blob"}""")) {
            val state = OwnerState(1, listOf(Row(Ref(entity, NOTE), 1, data)), emptyList(), emptyList(), emptyList())
            store.load(state)

            assertEquals(Purge.Refused(Purge.Why.STILL_NAMED), owner.purge(blob))
            assertEquals(state, store.state())
        }
    }

    @Test
    fun `a Capture goes with its words in the Outbox too, and the same commit again brings nothing back`() {
        applied(note(1, NOTE), commit(2, PHOTO to blob, OTHER_PHOTO to otherBlob))

        assertEquals(Purge.Purged(listOf(blob, otherBlob).sorted()), owner.purgeCapture(CAPTURE))

        assertFalse(SECRET in body(2))
        assertEquals("applied", apply(commit(3, PHOTO to blob, OTHER_PHOTO to otherBlob)).single().said("result"))
        assertFalse(SECRET in body(3))
        assertEquals(listOf("item:$NOTE"), store.state().rows.map { "${it.ref}" })
        assertEquals(Purge.Refused(Purge.Why.NOTHING_HELD), owner.purgeCapture(CAPTURE))
    }

    /** Judged before the first write: of two files the first would have gone. */
    @Test
    fun `a Capture stays whole while an Artifact or a layer names it or the last of its files`() {
        applied(commit(1, PHOTO to blob, OTHER_PHOTO to otherBlob))
        val last = maxOf(blob, otherBlob)
        val rows = store.state()
        for ((entity, data) in listOf(
            Entity.ARTIFACT to """{"subject_ref":"capture:$CAPTURE"}""", Entity.ARTIFACT to """{"content_sha256":"$last"}""", Entity.ANNOTATION_LAYER to """{"target_blob_sha256":"$last"}""",
        )) {
            val state = rows.copy(rows = rows.rows + Row(Ref(entity, NOTE), 9, data), changeSeq = 9)
            store.load(state)

            assertEquals(data, Purge.Refused(Purge.Why.STILL_NAMED), owner.purgeCapture(CAPTURE))
            assertEquals(state, store.state())
        }
    }

    @Test
    fun `an Artifact of another Blob is no reason to refuse, though the store gives its row`() {
        val generous = MemoryStore(isGenerous = true)
        val state = OwnerState(1, listOf(Row(Ref(Entity.ARTIFACT, NOTE), 1, """{"content_sha256":"$otherBlob"}""")), emptyList(), emptyList(), emptyList())
        generous.load(state)

        assertEquals(Purge.Purged(listOf(blob)), Owner(generous, { Instant.parse("2026-03-02T01:00:00Z") }, held::contains).purge(blob))

        assertEquals(state, generous.state())
    }
}
