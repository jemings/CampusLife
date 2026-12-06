package campuslife.wire

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AcceptFormTest {
    private val seoul = ZoneId.of("Asia/Seoul")

    @Test
    fun `an accept with nothing changed has no edits, and neither has one given back what was proposed`() {
        val form = formOf(create(EVENT))

        assertNull(form.edits(emptyMap()))
        assertNull(form.edits(form.cells.associateWith(form::proposed)))
    }

    @Test
    fun `only the cells changed go in the edits, and an emptied cell is left out rather than cleared`() {
        val form = formOf(create(EVENT))

        val edits = form.edits(
            mapOf(
                Cell.TITLE to CellValue.Text("동아리 박람회 2부"),
                Cell.BODY to CellValue.Empty,
                Cell.PLACE_TEXT to CellValue.Text(""),
                Cell.STARTS_AT to CellValue.Empty,
            ),
        )

        assertEquals(JsonObject(mapOf("title" to JsonPrimitive("동아리 박람회 2부"))), edits)
    }

    @Test
    fun `changed text goes out NFC`() {
        val edits = formOf(create(EVENT)).edits(mapOf(Cell.PLACE_TEXT to CellValue.Text("Café 2층")))

        assertEquals(JsonObject(mapOf("fields.place_text" to JsonPrimitive("Café 2층"))), edits)
    }

    @Test
    fun `a create offers the columns and the text and choice fields its kind defines, never course_id, organization_id or reminders`() {
        val columns = listOf(Cell.TITLE, Cell.BODY, Cell.STARTS_AT, Cell.DUE_AT, Cell.ENDS_AT, Cell.ALL_DAY)

        assertEquals(columns + listOf(Cell.PLACE_TEXT, Cell.URL), formOf(create(EVENT)).cells)
        assertEquals(columns + listOf(Cell.DUE_TEXT, Cell.SUBMISSION, Cell.PROGRESS, Cell.PRIORITY), formOf(create(ASSIGNMENT)).cells)
        assertEquals(
            columns + listOf(Cell.URL, Cell.DUE_TEXT, Cell.ELIGIBILITY_TEXT, Cell.DOCUMENTS_TEXT, Cell.PROGRESS, Cell.PRIORITY),
            formOf(create(OPPORTUNITY)).cells,
        )
        assertEquals(columns + listOf(Cell.SCOPE_TEXT, Cell.PRIORITY), formOf(create(EXAM)).cells)
        assertEquals(columns, formOf(create(NOTE)).cells)
    }

    @Test
    fun `a choice field goes out as its contract name`() {
        val edits = formOf(create(ASSIGNMENT)).edits(
            mapOf(Cell.PROGRESS to CellValue.OfProgress(Progress.IN_PROGRESS), Cell.PRIORITY to CellValue.OfPriority(Priority.HIGH)),
        )

        assertEquals(
            JsonObject(mapOf("fields.progress" to JsonPrimitive("in_progress"), "fields.priority" to JsonPrimitive("high"))),
            edits,
        )
    }

    @Test
    fun `a patch offers only the editable keys its set proposes and takes no other`() {
        val form = formOf(
            suggestion(
                "patch_item",
                """{"entity":"item","id":"$ITEM","set":{
                    "due_at":{"from":"2026-03-16T14:59:00.000Z","to":"2026-03-23T14:59:00.000Z"},
                    "fields.course_id":{"from":"$ITEM","to":"$OTHER_ITEM"}}}""",
            ),
        )

        assertEquals(listOf(Cell.DUE_AT), form.cells)
        assertEquals(CellValue.When(LocalDate.parse("2026-03-23"), LocalTime.parse("23:59")), form.proposed(Cell.DUE_AT))
        assertEquals(
            JsonObject(mapOf("due_at" to JsonPrimitive("2026-03-30T14:59:00.000Z"))),
            form.edits(mapOf(Cell.DUE_AT to CellValue.When(LocalDate.parse("2026-03-30"), LocalTime.parse("23:59")))),
        )
        assertThrows(IllegalArgumentException::class.java) { form.edits(mapOf(Cell.TITLE to CellValue.Text("과제 2"))) }
    }

    @Test
    fun `an add_relation has nothing to edit`() {
        val form = formOf(
            suggestion(
                "add_relation",
                """{"id":"item:$ITEM|about|capture:$CAPTURE","from":"item:$ITEM","type":"about","to":"capture:$CAPTURE"}""",
            ),
        )

        assertEquals(emptyList<Cell>(), form.cells)
        assertNull(form.edits(emptyMap()))
    }

    @Test
    fun `a suggestion of an action or with a Locator kind this build does not know cannot be accepted`() {
        val unknownAction = suggestion("merge_items", """{"ids":["$ITEM","$OTHER_ITEM"]}""")
        val unknownLocator = create(NOTE, evidence = """[{"v":1,"kind":"hologram_frame","blob":"$SHA","frame":3}]""")
        val knownLocator = create(NOTE, evidence = """[{"v":1,"kind":"pdf_page","blob":"$SHA","page":2}]""")

        assertEquals(false, unknownAction.acceptable())
        assertEquals(false, unknownLocator.acceptable())
        assertEquals(true, knownLocator.acceptable())
        assertNull(AcceptForm.of(unknownAction, seoul))
        assertNull(AcceptForm.of(unknownLocator, seoul))
    }

    @Test
    fun `times show and go out in the display zone`() {
        val form = formOf(create(ASSIGNMENT))

        assertEquals(CellValue.When(LocalDate.parse("2026-03-16"), LocalTime.parse("23:59")), form.proposed(Cell.DUE_AT))
        assertEquals(
            JsonObject(mapOf("due_at" to JsonPrimitive("2026-03-17T00:30:00.000Z"))),
            form.edits(mapOf(Cell.DUE_AT to CellValue.When(LocalDate.parse("2026-03-17"), LocalTime.parse("09:30")))),
        )
    }

    @Test
    fun `turning all-day on sends every date as a local date, the ones not changed too`() {
        val form = formOf(create(ASSIGNMENT))

        val edits = form.edits(
            mapOf(
                Cell.ALL_DAY to CellValue.Flag(true),
                Cell.DUE_AT to CellValue.When(LocalDate.parse("2026-03-18"), LocalTime.parse("23:59")),
            ),
        )

        assertEquals(
            buildJsonObject {
                put("all_day", true)
                putJsonObject("starts_at") {
                    put("date", "2026-03-09")
                    put("tz", "Asia/Seoul")
                }
                putJsonObject("due_at") {
                    put("date", "2026-03-18")
                    put("tz", "Asia/Seoul")
                }
            },
            edits,
        )
    }

    @Test
    fun `an all-day proposal shows its dates as days and keeps them local dates`() {
        val form = formOf(
            create("""{"kind":"event","title":"개교기념일","starts_at":{"date":"2026-05-15","tz":"Asia/Seoul"},"all_day":true,"fields":{}}"""),
        )

        assertEquals(CellValue.Flag(true), form.proposed(Cell.ALL_DAY))
        assertEquals(CellValue.When(LocalDate.parse("2026-05-15"), LocalTime.MIDNIGHT), form.proposed(Cell.STARTS_AT))
        assertNull(form.edits(mapOf(Cell.ALL_DAY to CellValue.Flag(true))))
        assertEquals(
            buildJsonObject {
                putJsonObject("starts_at") {
                    put("date", "2026-05-16")
                    put("tz", "Asia/Seoul")
                }
            },
            form.edits(mapOf(Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-05-16"), LocalTime.parse("10:00")))),
        )
    }

    @Test
    fun `turning all-day off sends every date as an instant`() {
        val form = formOf(create("""{"kind":"event","title":"개교기념일","starts_at":{"date":"2026-05-15","tz":"Asia/Seoul"},"all_day":true,"fields":{}}"""))

        assertEquals(
            buildJsonObject {
                put("all_day", false)
                put("starts_at", "2026-05-14T15:00:00.000Z")
            },
            form.edits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
        )
    }

    @Test
    fun `a patch of all-day dates keeps an edited date a local date`() {
        val form = formOf(
            suggestion(
                "patch_item",
                """{"entity":"item","id":"$ITEM","set":{
                    "due_at":{"from":{"date":"2026-03-16","tz":"Asia/Seoul"},"to":{"date":"2026-03-23","tz":"Asia/Seoul"}}}}""",
            ),
        )

        assertEquals(
            buildJsonObject {
                putJsonObject("due_at") {
                    put("date", "2026-03-30")
                    put("tz", "Asia/Seoul")
                }
            },
            form.edits(mapOf(Cell.DUE_AT to CellValue.When(LocalDate.parse("2026-03-30"), LocalTime.MIDNIGHT))),
        )
    }

    @Test
    fun `an edited all-day date keeps the zone its proposal named`() {
        val form = formOf(create("""{"kind":"event","title":"학회","starts_at":{"date":"2026-05-15","tz":"America/New_York"},"all_day":true,"fields":{}}"""))

        assertEquals(
            buildJsonObject {
                putJsonObject("starts_at") {
                    put("date", "2026-05-16")
                    put("tz", "America/New_York")
                }
            },
            form.edits(mapOf(Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-05-16"), LocalTime.MIDNIGHT))),
        )
    }

    @Test
    fun `turning all-day off in a patch goes back to the instant its set had before`() {
        val form = formOf(
            suggestion(
                "patch_item",
                """{"entity":"item","id":"$ITEM","set":{"all_day":{"from":null,"to":true},
                    "due_at":{"from":"2026-03-09T14:59:00.000Z","to":{"date":"2026-03-09","tz":"Asia/Seoul"}}}}""",
            ),
        )

        assertEquals(
            buildJsonObject {
                put("all_day", false)
                put("due_at", "2026-03-09T14:59:00.000Z")
            },
            form.edits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
        )
    }

    @Test
    fun `turning all-day off in a create puts every date in the zone of its first, and the end at the end of its day`() {
        val form = formOf(
            create(
                """{"kind":"event","title":"학회","starts_at":{"date":"2026-05-15","tz":"America/New_York"},
                    "ends_at":{"date":"2026-05-15","tz":"Asia/Seoul"},"all_day":true,"fields":{}}""",
            ),
        )

        assertEquals(
            buildJsonObject {
                put("all_day", false)
                put("starts_at", "2026-05-15T04:00:00.000Z")
                put("ends_at", "2026-05-16T04:00:00.000Z")
            },
            form.edits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
        )
    }

    @Test
    fun `a one-day all-day event turned off lasts that whole day`() {
        val form = formOf(
            create(
                """{"kind":"event","title":"개교기념일","starts_at":{"date":"2026-05-15","tz":"Asia/Seoul"},
                    "ends_at":{"date":"2026-05-15","tz":"Asia/Seoul"},"all_day":true,"fields":{}}""",
            ),
        )

        assertEquals(
            buildJsonObject {
                put("all_day", false)
                put("starts_at", "2026-05-14T15:00:00.000Z")
                put("ends_at", "2026-05-15T15:00:00.000Z")
            },
            form.edits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
        )
    }

    /** item.json: body is x-text, kept with LF line ends (E7). */
    @Test
    fun `a body goes out with LF line ends`() {
        val edits = formOf(create(EVENT)).edits(mapOf(Cell.BODY to CellValue.Text("첫 줄\r\n둘째 줄\r셋째 줄")))

        assertEquals(JsonObject(mapOf("body" to JsonPrimitive("첫 줄\n둘째 줄\n셋째 줄"))), edits)
    }

    @Test
    fun `a value of the wrong type for its cell is refused`() {
        val form = formOf(create(EVENT))

        assertThrows(IllegalArgumentException::class.java) { form.edits(mapOf(Cell.TITLE to CellValue.Flag(true))) }
        assertThrows(IllegalArgumentException::class.java) {
            form.edits(mapOf(Cell.STARTS_AT to CellValue.Text("2026-03-09")))
        }
    }

    private fun formOf(suggestion: Suggestion): AcceptForm = AcceptForm.of(suggestion, seoul)!!

    private fun create(item: String, evidence: String = "[]") = suggestion("create_item", item, evidence)

    private fun suggestion(action: String, proposed: String, evidence: String = "[]"): Suggestion =
        wireJson.decodeFromString(
            Suggestion.serializer(),
            """{"id":"$SUGGESTION","source_artifact_id":"$ARTIFACT","action":"$action","proposed":$proposed,
                "evidence":$evidence,"fingerprint":"$SHA","state":"open"}""",
        )

    private companion object {
        const val SUGGESTION = "3f1e2d3c-4b5a-4697-8a8b-9c0d1e2f3a4b"
        const val ARTIFACT = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
        const val ITEM = "16fd2706-8baf-433b-82eb-8c7fada847da"
        const val OTHER_ITEM = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
        const val CAPTURE = "0f8fad5b-d9cb-469f-a165-70867728950e"
        const val SHA = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
        const val EVENT =
            """{"kind":"event","title":"동아리 박람회","body":"학생회관 앞","starts_at":"2026-03-09T01:00:00.000Z","fields":{"place_text":"학생회관"}}"""
        const val ASSIGNMENT =
            """{"kind":"assignment","title":"과제 2","starts_at":"2026-03-09T00:00:00.000Z","due_at":"2026-03-16T14:59:00.000Z",
                "fields":{"course_id":"6ba7b810-9dad-41d1-80b4-00c04fd430c8","due_text":"3월 16일 23:59까지"}}"""
        const val OPPORTUNITY = """{"kind":"opportunity","title":"교환학생 모집","fields":{"category":"exchange"}}"""
        const val EXAM = """{"kind":"exam","title":"중간고사","fields":{"course_id":"6ba7b810-9dad-41d1-80b4-00c04fd430c8"}}"""
        const val NOTE = """{"kind":"note","title":"메모","fields":{}}"""
    }
}
