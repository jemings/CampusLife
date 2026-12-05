package campuslife.wire

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class InboxTest {
    @Test
    fun `rows of an entity this build does not know are left out`() {
        val rows = listOf(
            capture(1, rev = 1),
            CachedEntity(EntityName("annotation_layer"), uuid(0x99), 2, buildJsonObject { put("id", uuid(0x99)) }),
        )

        assertEquals(listOf(uuid(1)), Inbox.of(rows).captures.map { it.id })
    }

    @Test
    fun `rows of an entity the Inbox does not read are not decoded`() {
        val rows = listOf(
            capture(1, rev = 1),
            CachedEntity(EntityName.ITEM, uuid(0x98), 2, buildJsonObject { put("id", uuid(0x98)) }),
            CachedEntity(EntityName.ARTIFACT, uuid(0x97), 3, buildJsonObject { put("id", uuid(0x97)) }),
        )

        assertEquals(listOf(uuid(1)), Inbox.of(rows).captures.map { it.id })
    }

    @Test
    fun `the inbox of ten thousand captures and thirty thousand relations, timed`() {
        val rows = syntheticCache(captures = 10_000, relations = 30_000, suggestions = 1_000)
        repeat(3) { Inbox.of(rows) }

        val runs = (1..5).map {
            val start = System.nanoTime()
            val inbox = Inbox.of(rows)
            (System.nanoTime() - start) / 1_000_000 to inbox
        }

        val (_, inbox) = runs.first()
        assertEquals(5_000, inbox.captures.size)
        assertEquals(500, inbox.suggestions.size)
        println(
            "inbox timing (synthetic, JVM unit test): 10000 captures, 10000 attachments, 30000 relations, 1000 suggestions;" +
                " ${runs.map { it.first }.sorted().joinToString(" ")} ms over 5 runs",
        )
    }

    private fun uuid(n: Int) = "00000000-0000-4000-8000-%012x".format(n)

    private fun sha(n: Int) = "%064x".format(n)

    private fun capture(n: Int, rev: Long) = CachedEntity(
        EntityName.CAPTURE,
        uuid(n),
        rev,
        buildJsonObject {
            put("id", uuid(n))
            put("device_id", uuid(0xd))
            put("created_at", "2026-03-02T00:30:00.000Z")
            put("origin", buildJsonObject { put("type", "share") })
        },
    )

    /**
     * Captures with one Attachment each, half of them reached by an evidence Relation and the rest of the Relations
     * between Items; half of the Suggestions open.
     */
    private fun syntheticCache(captures: Int, relations: Int, suggestions: Int): List<CachedEntity> {
        var rev = 0L
        val rows = mutableListOf<CachedEntity>()
        for (n in 1..captures) {
            rows += capture(n, ++rev)
            val attachment = buildJsonObject {
                put("id", uuid(0x100000 + n))
                put("capture_id", uuid(n))
                put("blob_sha256", sha(n))
                put("role", "file")
                put("cloud_policy", "local_only")
            }
            rows += CachedEntity(EntityName.ATTACHMENT, uuid(0x100000 + n), ++rev, attachment)
        }
        for (n in 1..relations) {
            val from = "item:${uuid(0x200000 + n)}"
            val to = if (n <= captures / 2) "capture:${uuid(n)}" else "item:${uuid(0x300000 + n)}"
            rows += CachedEntity(EntityName.RELATION, "$from|evidence|$to", ++rev, relation(from, to))
        }
        for (n in 1..suggestions) {
            rows += CachedEntity(EntityName.SUGGESTION, uuid(0x400000 + n), ++rev, suggestion(n, open = n % 2 == 0))
        }
        return rows.shuffled(kotlin.random.Random(64))
    }

    private fun relation(from: String, to: String) = buildJsonObject {
        put("id", "$from|evidence|$to")
        put("from", from)
        put("type", "evidence")
        put("to", to)
    }

    private fun suggestion(n: Int, open: Boolean): JsonObject = buildJsonObject {
        put("id", uuid(0x400000 + n))
        put("source_artifact_id", uuid(0xa))
        put("action", "create_item")
        put(
            "proposed",
            buildJsonObject {
                put("kind", "task")
                put("title", "과제 $n")
                put("fields", buildJsonObject { put("progress", "inbox") })
            },
        )
        put("evidence", buildJsonArray { add(buildJsonObject { put("v", 1); put("kind", "document"); put("blob", sha(n)) }) })
        put("fingerprint", sha(0x400000 + n))
        put("state", JsonPrimitive(if (open) "open" else "dismissed"))
    }
}
