package campuslife.android.data

import android.database.SQLException
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.agenda.AgendaList
import campuslife.wire.CreateItem
import campuslife.wire.CreateRelation
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.Mutation
import campuslife.wire.Progress
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.Snapshot
import campuslife.wire.TaskFields
import campuslife.wire.wireJson
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReviewTest {
    private val db = memoryDatabase()
    private val review = Review(db)

    @After
    fun close() = db.close()

    @Test
    fun `making an Item of an unclassified capture takes the capture out of the Inbox at once, and twice makes one`() {
        val capture = held(capture())
        assertEquals(listOf(capture), shown().captures.map { it.id })

        val item = review.makeItem(capture, "학생회 공지", ItemKind.TASK)!!
        assertNull(review.makeItem(capture, "학생회 공지", ItemKind.TASK))

        assertEquals(emptyList<String>(), shown().captures.map { it.id })
        val (create, relate) = db.applied()
        assertEquals(item, (create as CreateItem).id)
        assertEquals(ItemData(kind = ItemKind.TASK, title = "학생회 공지", body = "메모", fields = TaskFields(Progress.PLANNED).toJson()), create.data)
        assertEquals("item:$item|evidence|capture:$capture", (relate as CreateRelation).id)
        assertEquals(RelationData("item:$item", RelationType.EVIDENCE, "capture:$capture"), relate.data)
    }

    @Test
    fun `an Item is made only of the kinds a capture can become, and with a title`() {
        val capture = held(capture())

        assertThrows(IllegalArgumentException::class.java) { review.makeItem(capture, "과제 2", ItemKind.ASSIGNMENT) }
        assertThrows(IllegalArgumentException::class.java) { review.makeItem(capture, "공지", ItemKind.ANNOUNCEMENT) }
        assertThrows(IllegalArgumentException::class.java) { review.makeItem(capture, "", ItemKind.TASK) }
        assertEquals(emptyList<Mutation>(), db.applied())
    }

    /** An Item no list shows would take what was captured out of the user's sight. */
    @Test
    fun `a capture is made into an Item of each kind offered, and the "할 일" list or "노트" shows it`() {
        val kinds = Review.MADE_KINDS.toList()
        assertEquals(listOf(ItemKind.TASK, ItemKind.ASSIGNMENT, ItemKind.OPPORTUNITY, ItemKind.NOTE), kinds)
        val captures = kinds.map { held(capture()) }
        course()

        val made = kinds.zip(captures).map { (kind, capture) -> kind to review.makeItem(capture, "항목", kind, courseId = COURSE) }

        val created = db.applied().filterIsInstance<CreateItem>()
        assertEquals(made.map { (kind, id) -> id to kind }, created.map { it.id to it.data.kind })
        val listed = AgendaList.of(UserData(db).items(), emptySet(), LocalDate.parse("2026-03-02")).rows
        val notes = runBlocking { Notes(ownerOf(db), emptyFolder()).observe().first() }
        assertEquals(made.toSet(), (listed.map { it.itemId } + notes.map { it.id }).map { id -> created.single { it.id == id }.data.kind to id }.toSet())
        assertEquals(emptyList<String>(), shown().captures.map { it.id })
    }

    @Test
    fun `an assignment is made of a capture for its course, which the other kinds take none of`() {
        val (assignment, task) = held(capture()) to held(capture())
        // One that is gone is asked of an assignment alone.
        review.makeItem(task, "할 일", ItemKind.TASK, COURSE)
        assertEquals(null, review.makeItem(assignment, "보고서", ItemKind.ASSIGNMENT, COURSE))
        course()
        review.makeItem(assignment, "보고서", ItemKind.ASSIGNMENT, COURSE)

        assertEquals(
            listOf("""{"progress":"planned"}""", """{"course_id":"$COURSE"}"""),
            db.applied().filterIsInstance<CreateItem>().map { "${it.data.fields}" },
        )
    }

    @Test
    fun `a title of spaces alone makes no Item`() {
        val capture = held(capture())

        assertThrows(IllegalArgumentException::class.java) { review.makeItem(capture, "  ", ItemKind.TASK) }
        assertEquals(emptyList<Mutation>(), db.applied())
    }

    /** An Item kind of a later version, or a full disk: the Capture stays in the Inbox as it was. */
    @Test
    fun `an Item the store does not take leaves the capture unclassified, and no half of the pair behind`() {
        val capture = held(capture())
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER second BEFORE INSERT ON mutation_outbox WHEN NEW.entity = 'relation' BEGIN SELECT RAISE(ABORT, 'disk full'); END")

        assertThrows(SQLException::class.java) { review.makeItem(capture, "학생회 공지", ItemKind.TASK) }

        assertEquals(listOf(capture), shown().captures.map { it.id })
        assertEquals(emptyList<Mutation>(), db.applied())
        assertEquals(emptyList<CachedRow>(), db.cache().rowsOf("item"))
    }

    @Test
    fun `a suggestion of an action or with a Locator kind this build does not know is shown, and no one that was decided`() {
        val action = held(suggestion("""{"ids":["$ITEM"]}""", action = "merge_items"))
        val locator = held(suggestion(create("메모", "note"), evidence = """[{"v":1,"kind":"hologram_frame","blob":"$SHA","frame":3}]"""))
        held(suggestion(create("과제 2", "assignment"), state = "dismissed"))

        assertEquals(setOf(action, locator), shown().cards.map { it.suggestion.id }.toSet())
    }

    @Test
    fun `a card whose conflicting pair was accepted says so`() {
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        held(suggestion(create("시험 3월 20일", "note"), id = first, conflictsWith = second))
        held(suggestion(create("시험 3월 27일", "note"), id = second, conflictsWith = first))
        assertEquals(listOf(false, false), shown().cards.map { it.pairAccepted })

        held(suggestion(create("시험 3월 27일", "note"), id = second, conflictsWith = first, state = "accepted"))

        assertEquals(listOf(first to true), shown().cards.map { it.suggestion.id to it.pairAccepted })
    }

    @Test
    fun `a card carries what the current snapshot its web_snapshot Locator rests on was fetched as`() {
        val page = "https://club.example.invalid/notice"
        cache("artifact", OLD_SNAPSHOT, snapshot(OLD_SNAPSHOT, "https://club.example.invalid/old", "2026-03-01T00:00:00.000Z").toString())
        cache("artifact", NEW_SNAPSHOT, snapshot(NEW_SNAPSHOT, page, "2026-03-02T00:00:00.000Z").toString())
        val id = held(suggestion(create("동아리 공지", "note"), evidence = """[{"v":1,"kind":"web_snapshot","blob":"$SHA","url":"$page"}]"""))

        assertEquals(
            mapOf(SHA to Snapshot(page, "text/html", Instant.parse("2026-03-02T00:00:00Z"))),
            shown().cards.single().snapshots,
        )
    }

    @Test
    fun `a card carries the snapshot a doc_path Locator on a web page rests on, so its excerpt is asked`() {
        val page = "https://club.example.invalid/notice"
        cache("artifact", NEW_SNAPSHOT, snapshot(NEW_SNAPSHOT, page, "2026-03-02T00:00:00.000Z").toString())
        cache("artifact", NEW_EXTRACTION, extraction(NEW_EXTRACTION, BODY, "2026-03-02T00:00:01.000Z").toString())
        val id = held(
            suggestion(
                create("동아리 공지", "note"),
                evidence = """[{"v":1,"kind":"doc_path","blob":"$SHA","heading_path":["모집 안내"],"block_index":0}]""",
            ),
        )

        val card = shown().cards.single()

        assertEquals(mapOf(SHA to Snapshot(page, "text/html", Instant.parse("2026-03-02T00:00:00Z"))), card.snapshots)
        assertEquals(
            Excerpts.Ask(SHA, Excerpts.Extraction(NEW_EXTRACTION, BODY), Locator.DocPath(1, SHA, listOf("모집 안내"), 0)),
            Excerpts.ask(card.suggestion.locators().single(), card.snapshots, card.extractions),
        )
    }

    @Test
    fun `a card carries the current extraction of the page its evidence rests on, the newer of two`() {
        cache("artifact", NEW_SNAPSHOT, snapshot(NEW_SNAPSHOT, "https://club.example.invalid/notice", "2026-03-02T00:00:00.000Z").toString())
        cache("artifact", OLD_EXTRACTION, extraction(OLD_EXTRACTION, "cd".repeat(32), "2026-03-01T00:00:01.000Z").toString())
        cache("artifact", NEW_EXTRACTION, extraction(NEW_EXTRACTION, BODY, "2026-03-02T00:00:01.000Z").toString())
        val id = held(suggestion(create("동아리 공지", "note"), evidence = """[{"v":1,"kind":"web_snapshot","blob":"$SHA","url":"https://club.example.invalid/notice"}]"""))

        assertEquals(mapOf(SHA to Excerpts.Extraction(NEW_EXTRACTION, BODY)), shown().cards.single().extractions)
    }

    @Test
    fun `a capture classified only through its blob, or as the from of a relation, is not made into an Item`() {
        val viaBlob = uuid(901, 1)
        val viaFrom = uuid(902, 1)
        val sha = "%064x".format(901)
        val other = "item:${uuid(903, 3)}"
        cache("capture", viaBlob, capture(viaBlob))
        cache("capture", viaFrom, capture(viaFrom, minute = 1))
        cache("attachment", uuid(901, 2), """{"id":"${uuid(901, 2)}","capture_id":"$viaBlob","blob_sha256":"$sha","role":"photo","cloud_policy":"local_only"}""")
        cache("relation", "$other|evidence|blob:$sha", """{"id":"$other|evidence|blob:$sha","from":"$other","type":"evidence","to":"blob:$sha"}""")
        cache("relation", "capture:$viaFrom|about|$other", """{"id":"capture:$viaFrom|about|$other","from":"capture:$viaFrom","type":"about","to":"$other"}""")

        assertEquals(emptyList<String>(), shown().captures.map { it.id })
        assertNull(review.makeItem(viaBlob, "메모", ItemKind.TASK))
        assertNull(review.makeItem(viaFrom, "메모", ItemKind.TASK))
    }

    @Test
    fun `a carry of handwriting says how many pages go and how many have some there, again as the layers change`() {
        val (old, new, slides) = Triple("0a".repeat(32), "0b".repeat(32), "0c".repeat(32))
        val proposed = """{"from":"$old","to":"$new"}"""
        val id = UUID.randomUUID().toString()
        cache("suggestion", id, suggestion(proposed, action = "carry_ink", id = id))
        assertEquals(Review.Carry(null, null, pages = 0, met = 0), shown().cards.single().carry)

        val rows = listOf(
            HubRows.attachment(801, 800, old, "file", "week3.pdf"), HubRows.attachment(802, 800, slides, "file", "week3.pptx"),
            HubRows.artifact(803, "rendition", "blob:$slides", new, "2026-03-02T05:00:00.000Z"),
            HubRows.layer(811, old, 1, BODY), HubRows.layer(812, old, 1, BODY), HubRows.layer(813, old, 2, BODY),
            HubRows.layer(814, old, 3, BODY, ink = false), HubRows.layer(815, old, 4, BODY, adoptedBy = 811),
            HubRows.layer(816, old, 5, BODY), HubRows.layer(817, new, 2, BODY), HubRows.layer(818, new, 5, BODY, ink = false),
            HubRows.layer(819, new, 9, BODY),
        )
        runBlocking {
            val seen = async(Dispatchers.IO) {
                review.observe().first { it.cards.single().carry == Review.Carry("week3.pdf", "week3.pptx", pages = 3, met = 1) }
            }
            rows.forEach(db.cache()::put)
            withTimeout(10_000) { seen.await() }
        }
    }

    @Test
    fun `the Inbox of a large cache is computed from its rows, and the time is printed`() {
        val (captures, suggestions) = 10_000 to 1_000
        db.inTransaction {
            repeat(captures) { n ->
                val capture = uuid(n, 1)
                val attachment = uuid(n, 2)
                val sha = "%064x".format(n)
                cache("capture", capture, capture(capture, minute = n))
                cache("attachment", attachment, """{"id":"$attachment","capture_id":"$capture","blob_sha256":"$sha","role":"photo","cloud_policy":"local_only"}""")
                cache("item", uuid(n, 3), """{"id":"${uuid(n, 3)}","kind":"note","schema_version":1,"title":"메모 $n","fields":{},"rev":$n}""")
                val artifact = uuid(n, 5)
                cache(
                    "artifact",
                    artifact,
                    if (n % 5 == 0) {
                        """{"id":"$artifact","artifact_type":"web_snapshot","subject_ref":"capture:$capture","job_key":"$sha",
                            "pipeline_version":"1","input_hashes":[],"content_blob":"$sha","created_at":"2026-03-02T00:00:00.000Z",
                            "fetched":{"final_url":"https://club.example.invalid/$n","media_type":"text/html"}}"""
                    } else {
                        """{"id":"$artifact","artifact_type":"extraction","subject_ref":"blob:$sha","job_key":"$sha",
                            "pipeline_version":"1","input_hashes":["$sha"],"content_blob":"$sha","created_at":"2026-03-02T00:00:00.000Z"}"""
                    },
                )
                if (n % 2 == 0) {
                    repeat(6) { k ->
                        val to = if (k % 2 == 0) "capture:$capture" else "blob:$sha"
                        val from = "item:${uuid(n, 10 + k)}"
                        cache("relation", "$from|about|$to", """{"id":"$from|about|$to","from":"$from","type":"about","to":"$to"}""")
                    }
                }
            }
            repeat(suggestions) { n ->
                val id = uuid(n, 4)
                val evidence = if (n % 2 == 0) """[{"v":1,"kind":"web_snapshot","blob":"${"%064x".format(5 * n)}","url":"https://club.example.invalid/${5 * n}"}]""" else "[]"
                cache("suggestion", id, suggestion(create("과제 $n", "note"), id = id, state = if (n % 4 == 0) "dismissed" else "open", evidence = evidence))
            }
        }

        val times = (1..5).map {
            val started = System.nanoTime()
            val shown = shown()
            val millis = (System.nanoTime() - started) / 1_000_000
            assertEquals(captures / 2, shown.captures.size)
            assertEquals(suggestions * 3 / 4, shown.cards.size)
            assertEquals(suggestions / 4, shown.cards.count { it.snapshots.isNotEmpty() })
            millis
        }

        val checks = (1..5).map {
            val started = System.nanoTime()
            assertNull(review.makeItem(uuid(2 * it, 1), "메모", ItemKind.TASK))
            (System.nanoTime() - started) / 1_000_000
        }

        val makes = (1..5).map {
            val started = System.nanoTime()
            assertNotNull(review.makeItem(uuid(2 * it + 1, 1), "메모", ItemKind.TASK))
            (System.nanoTime() - started) / 1_000_000
        }

        println(
            "Inbox from cache rows (10000 captures, 10000 attachments, 30000 relations, 1000 suggestions, 10000 items, " +
                "10000 artifacts of which 2000 web_snapshot): ${times.joinToString(" ")} ms",
        )
        println("makeItem's check of a classified Capture: ${checks.joinToString(" ")} ms")
        println("makeItem of an unclassified Capture, every anchor missed, its two writes included: ${makes.joinToString(" ")} ms")
    }

    /** An extraction of the page [SHA] whose body is [body]. */
    private fun extraction(id: String, body: String, createdAt: String): JsonObject = wireJson.parseToJsonElement(
        """{"id":"$id","artifact_type":"extraction","subject_ref":"blob:$SHA","job_key":"${"34".repeat(32)}","pipeline_version":"1",
            "input_hashes":["$SHA"],"content_blob":"$body","created_at":"$createdAt"}""",
    ).jsonObject

    private fun snapshot(id: String, finalUrl: String, createdAt: String): JsonObject = wireJson.parseToJsonElement(
        """{"id":"$id","artifact_type":"web_snapshot","subject_ref":"capture:$ITEM","job_key":"$SHA","pipeline_version":"1",
            "input_hashes":[],"content_blob":"$SHA","created_at":"$createdAt","fetched":{"final_url":"$finalUrl","media_type":"text/html"}}""",
    ).jsonObject

    private fun shown(): Review.Shown = runBlocking { review.observe().first() }

    /** Has the store hold the Suggestion or Capture [row]; returns its id. */
    private fun course() = cache("item", COURSE, """{"id":"$COURSE","kind":"course","schema_version":1,"title":"자료구조","fields":{},"rev":1}""")

    private fun held(row: String): String {
        val json = wireJson.parseToJsonElement(row).jsonObject
        val id = json.getValue("id").jsonPrimitive.content
        cache(if ("action" in json) "suggestion" else "capture", id, json.toString())
        return id
    }

    private fun cache(entity: String, id: String, data: String) = db.cache().put(CachedRow(entity, id, ++rev, data))

    private var rev = 0L

    private fun uuid(n: Int, part: Int) = "%08x-%04x-4000-8000-%012x".format(n, part, n)

    private fun create(title: String, kind: String): String =
        when (kind) {
            "assignment" -> """{"kind":"assignment","title":"$title","due_at":"2026-03-16T14:59:00.000Z","fields":{"course_id":"$ITEM"}}"""
            else -> """{"kind":"$kind","title":"$title","fields":{}}"""
        }

    private fun suggestion(
        proposed: String,
        action: String = "create_item",
        id: String = UUID.randomUUID().toString(),
        state: String = "open",
        evidence: String = "[]",
        conflictsWith: String? = null,
    ): String {
        val pair = conflictsWith?.let { ""","conflicts_with":["$it"]""" }.orEmpty()
        return """{"id":"$id","source_artifact_id":"$ARTIFACT","action":"$action","proposed":$proposed,"evidence":$evidence,
            "fingerprint":"$SHA","state":"$state"$pair}"""
    }

    private fun capture(id: String = UUID.randomUUID().toString(), minute: Int = 0): String =
        """{"id":"$id","device_id":"${DEVICE}","created_at":"${Instant.parse("2026-03-02T00:00:00Z").plusSeconds(60L * minute)}","origin":{"type":"manual"},"user_note":"메모"}"""
            .replace("Z\"", ".000Z\"")

    private companion object {
        const val COURSE = "6a0c2b1a-8d3e-4f6a-9b7c-2e1d0a9f8b7c"
        const val DEVICE = "5f0c2b1a-8d3e-4f6a-9b7c-2e1d0a9f8b7c"
        const val OLD_SNAPSHOT = "1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081"
        const val NEW_SNAPSHOT = "2c3d4e5f-6071-4829-8b3c-4d5e6f708192"
        const val OLD_EXTRACTION = "3d4e5f60-7182-4930-9c4d-5e6f70819203"
        const val NEW_EXTRACTION = "4e5f6071-8293-4a41-8d5e-6f7081920314"
        val BODY = "ab".repeat(32)
        const val ARTIFACT = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
        const val ITEM = "16fd2706-8baf-433b-82eb-8c7fada847da"
        const val SHA = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
    }
}
