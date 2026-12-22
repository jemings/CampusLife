package campuslife.wire

import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * artifact/body as the app reads a note and a transcript: the whole body at once, the warnings after the blocks as the
 * Hub stores them, the open values by name, and nothing past 1 MiB.
 */
class ArtifactBodyTest {
    private val fixtures = File(System.getProperty("campuslife.contract.fixtures"))

    private fun fixture(path: String): String = fixtures.resolve(path).readText()

    private fun read(json: String): ArtifactBody = ArtifactBody.read(json.byteInputStream())

    /** A body of one block with [members] beside its id, type and refs. */
    private fun block(type: String, members: String = "", refs: String = ""): ArtifactBody.Block =
        read("""{"v": 1, "blocks": [{"id": "a", "block_type": "$type", $members "refs": [$refs]}]}""").blocks.single()

    private fun assertRefused(json: String) {
        assertThrows(json.take(120), IllegalArgumentException::class.java) { read(json) }
    }

    @Test
    fun `every body fixture reads with all its blocks and warnings`() {
        val bodies = listOf("valid", "forward").flatMap { kind ->
            fixtures.resolve("$kind/artifact").walk().filter { it.extension == "json" && it.parentFile.name != "artifact" }
        }
        assertTrue("${bodies.size} body fixtures", bodies.size >= 30)
        for (file in bodies) {
            val written = wireJson.parseToJsonElement(file.readText()).jsonObject
            val blocks = written.getValue("blocks").jsonArray.map { it.jsonObject }
            val warnings = written["warnings"]?.jsonArray.orEmpty().map { it.jsonObject }

            val body = ArtifactBody.read(file.inputStream())

            assertEquals(file.path, blocks.map { it.getValue("id").jsonPrimitive.content }, body.blocks.map { it.id })
            assertEquals(file.path, blocks.map { it.getValue("block_type").jsonPrimitive.content }, body.blocks.map { it.type })
            assertEquals(file.path, blocks.map { it["text"]?.jsonPrimitive?.content }, body.blocks.map { it.text })
            assertEquals(file.path, blocks.map { it.getValue("refs").jsonArray.size }, body.blocks.map { it.refs.size })
            assertEquals(file.path, warnings.map { it.getValue("code").jsonPrimitive.content }, body.warnings.map { it.code })
        }
    }

    @Test
    fun `a session note keeps its blocks, refs and the warning after them`() {
        val stored = canonical(wireJson.parseToJsonElement(fixture("valid/artifact/lecture_note/session_note.json"))).toString()
        assertTrue(stored.indexOf("\"warnings\"") > stored.indexOf("\"blocks\""))

        val body = read(stored)

        assertEquals(listOf("heading", "paragraph", "paragraph", "question", "quiz"), body.blocks.map { it.type })
        assertEquals("연결 리스트: 삽입과 삭제", body.blocks[0].text)
        assertEquals(JsonObject(mapOf("level" to JsonPrimitive(1))), body.blocks[0].payload)
        assertEquals(
            listOf(Locator.Slide(1, "40df226e7f269f96a7576d4ff2506ebb7fd15d383a20cab6e49333c95131cc34", slide = 3)),
            body.blocks[0].refs,
        )
        assertEquals(
            Locator.MediaTime(1, MediaAnchor.Capture("6ba7b810-9dad-41d1-80b4-00c04fd430c8"), startMs = 6200, endMs = 14800),
            body.blocks[1].refs.first(),
        )
        assertEquals(emptyList<Locator>(), body.blocks[2].refs)
        assertEquals(
            ArtifactBody.Quiz(listOf("O(1)", "O(log n)", "O(n)"), answer = 0, explanation = "앞 노드의 next만 바꿉니다."),
            body.blocks[4].quiz,
        )
        assertEquals(listOf(ArtifactBody.Warning("inputs_excluded", 2)), body.warnings)
    }

    @Test
    fun `a body without warnings has none`() {
        val body = read(fixture("valid/artifact/lecture_note/from_one_segment.json"))

        assertEquals(emptyList<ArtifactBody.Warning>(), body.warnings)
        assertEquals(1, body.blocks.size)
    }

    @Test
    fun `a transcript's blocks rest on its segment`() {
        val segment = MediaAnchor.Blob("1b0df538e72bcb5f9e75a2860fa21a53a39307e35f01dacd5781e63f99f17dc1")

        assertEquals(
            listOf(
                listOf(Locator.MediaTime(1, segment, 0, 6200)),
                listOf(Locator.MediaTime(1, segment, 6200, 14800)),
                listOf(Locator.MediaTime(1, segment, 14800, 15600), Locator.MediaTime(1, segment, 15600, 19000)),
            ),
            read(fixture("valid/artifact/transcript/three_paragraphs.json")).blocks.map { it.refs },
        )
    }

    @Test
    fun `an unknown block type and Locator kind come by name`() {
        val formula = read(fixture("forward/artifact/body/unknown_block_type.json")).blocks.first()
        assertEquals("formula" to "요약", formula.type to formula.text)

        val refs = read(fixture("forward/artifact/body/unknown_locator_kind.json")).blocks[1].refs
        assertEquals("hologram", (refs.last() as Locator.Unknown).kind)
    }

    @Test
    fun `a body of a later version reads what this build knows of it`() {
        val body = read(
            """{"v": 9, "mood": {}, "blocks": [{"id": "a", "block_type": "paragraph", "text": "글", "refs": [], "glow": 1}],
                "warnings": [{"code": "something_new", "since": 9}]}""",
        )

        assertEquals("글", body.blocks.single().text)
        assertEquals(listOf(ArtifactBody.Warning("something_new", null)), body.warnings)
    }

    @Test
    fun `a warning keeps its code whatever its payload says, and an integer count only`() {
        val counts = listOf(
            """{"count": 3}""" to 3L,
            """{"count": 1, "why": "x"}""" to 1L,
            """{"count": 9223372036854775807}""" to Long.MAX_VALUE,
            """{"count": 9223372036854775808}""" to null,
            """{"count": -1}""" to -1L,
            """{"count": 2.0}""" to null,
            """{"count": 1e3}""" to null,
            """{"count": "3"}""" to null,
            """{"count": true}""" to null,
            """{"count": null}""" to null,
            """{}""" to null,
            """[3]""" to null,
            """null""" to null,
        )
        val warnings = counts.withIndex().joinToString { (n, each) -> """{"code": "code_${'a' + n}", "payload": ${each.first}}""" }

        assertEquals(
            counts.mapIndexed { n, (_, count) -> ArtifactBody.Warning("code_${'a' + n}", count) } + ArtifactBody.Warning("bare", null),
            read("""{"blocks": [], "v": 1, "warnings": [$warnings, {"code": "bare"}]}""").warnings,
        )
    }

    @Test
    fun `the same warning twice is two warnings`() {
        val twice = """{"code": "inputs_cut", "payload": {"count": 1}}"""

        assertEquals(2, read("""{"blocks": [], "warnings": [$twice, $twice]}""").warnings.size)
    }

    @Test
    fun `two blocks of one id are both kept, in order`() {
        val body = read(
            """{"blocks": [{"id": "a", "block_type": "paragraph", "text": "하나", "refs": []},
                           {"id": "a", "block_type": "paragraph", "text": "둘", "refs": []}]}""",
        )

        assertEquals(listOf("a" to "하나", "a" to "둘"), body.blocks.map { it.id to it.text })
    }

    @Test
    fun `text comes as the Hub wrote it, not normalized`() {
        val decomposed = "\u1100\u1161\u11a8 e\u0301 \uD83D\uDCDA"

        assertEquals(decomposed, block("paragraph", """"text": "$decomposed",""").text)
    }

    @Test
    fun `a quiz gives its choices, and its answer only when it is one of them`() {
        fun quiz(payload: String) = block("quiz", """"text": "?", "payload": $payload,""").quiz

        val two = listOf("가", "나")
        assertEquals(ArtifactBody.Quiz(two, 1, "까닭"), quiz("""{"choices": ["가", "나"], "answer": 1, "explanation": "까닭"}"""))
        for (answer in listOf("2", "-1", "4294967296", "9223372036854775808", "1.0", "true", "\"1\"", "null")) {
            assertEquals(answer, ArtifactBody.Quiz(two, null, null), quiz("""{"choices": ["가", "나"], "answer": $answer}"""))
        }
        assertEquals(ArtifactBody.Quiz(two, null, null), quiz("""{"choices": ["가", 3, "나"], "explanation": 4}"""))
        assertEquals(ArtifactBody.Quiz(emptyList(), null, null), quiz("""{"choices": "가", "answer": 0}"""))
        assertEquals(ArtifactBody.Quiz(emptyList(), null, null), block("quiz", """"text": "?",""").quiz)
        assertNull(block("question", """"payload": {"choices": ["가", "나"], "answer": 0},""").quiz)
    }

    @Test
    fun `a body of one mebibyte reads and one byte more does not`() {
        assertEquals(1 shl 20, ArtifactBody.MAX_BYTES)
        val body = """{"blocks": [], "v": 1, "warnings": [{"code": "inputs_cut"}]}"""
        val padded = body + " ".repeat(ArtifactBody.MAX_BYTES - body.length)

        assertEquals(1, read(padded).warnings.size)
        assertRefused("$padded ")
    }

    @Test
    fun `the bound counts bytes, not characters`() {
        val text = "가".repeat(ArtifactBody.MAX_BYTES / 2)

        assertRefused("""{"blocks": [{"id": "a", "block_type": "paragraph", "text": "$text", "refs": []}]}""")
    }

    @Test
    fun `of a body past the bound no more than one byte past it is read`() {
        val endless = object : InputStream() {
            var given = 0

            override fun read(): Int {
                check(given <= ArtifactBody.MAX_BYTES) { "read past the bound" }
                given++
                return ' '.code
            }
        }

        val refused = assertThrows(IllegalArgumentException::class.java) { ArtifactBody.read(endless) }

        assertTrue("$refused", refused.message.orEmpty().contains("${ArtifactBody.MAX_BYTES}"))
    }

    @Test
    fun `a body that comes a few bytes at a time is read whole`() {
        val bytes = fixture("valid/artifact/lecture_note/session_note.json").toByteArray()
        val trickle = object : InputStream() {
            val all = bytes.inputStream()

            override fun read(): Int = all.read()

            override fun read(b: ByteArray, off: Int, len: Int): Int = all.read(b, off, minOf(len, 7))
        }

        assertEquals(5 to 1, ArtifactBody.read(trickle).let { it.blocks.size to it.warnings.size })
    }

    @Test
    fun `a copy that cannot be read is not said to be a broken body`() {
        val gone = object : InputStream() {
            override fun read(): Int = throw FileNotFoundException("cleared")
        }

        assertThrows(FileNotFoundException::class.java) { ArtifactBody.read(gone) }
    }

    @Test
    fun `a body that is no artifact body does not read`() {
        fun blockOf(members: String) = """{"blocks": [{$members}]}"""

        fun ref(json: String) = blockOf(""""id": "a", "block_type": "paragraph", "refs": [$json]""")

        listOf(
            "",
            "not json",
            "[]",
            "null",
            """{"v": 1}""",
            """{"blocks": {}}""",
            """{"blocks": [3]}""",
            """{"blocks": []""",
            """{"blocks": []} {}""",
            "\uFEFF" + """{"blocks": []}""",
            blockOf(""""block_type": "paragraph", "refs": []"""),
            blockOf(""""id": 1, "block_type": "paragraph", "refs": []"""),
            blockOf(""""id": "a", "refs": []"""),
            blockOf(""""id": "a", "block_type": null, "refs": []"""),
            blockOf(""""id": "a", "block_type": "paragraph""""),
            blockOf(""""id": "a", "block_type": "paragraph", "text": 1, "refs": []"""),
            blockOf(""""id": "a", "block_type": "paragraph", "text": null, "refs": []"""),
            blockOf(""""id": "a", "block_type": "paragraph", "payload": [], "refs": []"""),
            ref("3"),
            ref("""{"v": 1}"""),
            ref("""{"v": 1, "kind": 7}"""),
            ref("""{"v": 1, "kind": "pdf_page"}"""),
            ref("""{"v": 1, "kind": "pdf_page", "blob": "b", "page": 9223372036854775808}"""),
            ref("""{"v": 1, "kind": "doc_path", "blob": "b", "heading_path": [], "block_index": -1}"""),
            """{"blocks": [], "warnings": {}}""",
            """{"blocks": [], "warnings": null}""",
            """{"blocks": [], "warnings": ["inputs_cut"]}""",
            """{"blocks": [], "warnings": [{"payload": {"count": 1}}]}""",
            """{"blocks": [], "warnings": [{"code": 1}]}""",
        ).forEach(::assertRefused)
    }

    @Test
    fun `bytes that are not UTF-8 are no body`() {
        val body = """{"blocks": [], "warnings": [{"code": "x?"}]}""".toByteArray()
        body[body.indexOf('?'.code.toByte())] = 0xFF.toByte()

        assertThrows(IllegalArgumentException::class.java) { ArtifactBody.read(body.inputStream()) }
    }

    /** The message goes to the log with the exception. */
    @Test
    fun `a body whose JSON does not parse is refused without a word of its text`() {
        val refused = assertThrows(IllegalArgumentException::class.java) {
            read("""{"blocks": [{"id": "a", "block_type": "paragraph", "refs": [], "text": "상담 내용" "다음 상담"}]}""")
        }

        assertFalse("$refused", generateSequence<Throwable>(refused) { it.cause }.any { "상담" in it.toString() })
    }

    @Test
    fun `a body nested too deep to walk is refused, and brackets in its text nest nothing`() {
        val deep = 200_000
        for ((open, close) in listOf("[" to "]", """{"a":""" to "}")) {
            val nested = open.repeat(deep / open.length) + "1" + close.repeat(deep / open.length)
            assertRefused("""{"blocks": [{"id": "a", "block_type": "paragraph", "refs": [], "payload": {"a": $nested}}]}""")
        }

        val brackets = "\\\"" + "[{".repeat(deep)
        assertEquals("\"" + "[{".repeat(deep), block("paragraph", """"text": "$brackets",""").text)
    }

    /** [json] with the members of every object sorted, as the Hub's canonical_json stores a body. */
    private fun canonical(json: JsonElement): JsonElement = when (json) {
        is JsonObject -> JsonObject(json.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(json.map(::canonical))
        else -> json
    }
}
