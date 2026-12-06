package campuslife.wire

import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

        assertNull(form.okEdits(emptyMap()))
        assertNull(form.okEdits(form.cells.associateWith(form::proposed)))
    }

    @Test
    fun `only the cells changed go in the edits, and an emptied cell is left out rather than cleared`() {
        val form = formOf(create(EVENT))

        val edits = form.okEdits(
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
        val edits = formOf(create(EVENT)).okEdits(mapOf(Cell.PLACE_TEXT to CellValue.Text("Café 2층")))

        assertEquals(JsonObject(mapOf("fields.place_text" to JsonPrimitive("Café 2층"))), edits)
    }

    @Test
    fun `a create offers the columns and the text and choice fields its kind defines, never course_id, organization_id or reminders`() {
        val columns = listOf(Cell.TITLE, Cell.BODY, Cell.STARTS_AT, Cell.DUE_AT, Cell.ENDS_AT, Cell.ALL_DAY)

        assertEquals(columns + listOf(Cell.CATEGORY, Cell.PLACE_TEXT, Cell.URL), formOf(create(EVENT)).cells)
        assertEquals(columns + listOf(Cell.DUE_TEXT, Cell.SUBMISSION, Cell.PROGRESS, Cell.PRIORITY), formOf(create(ASSIGNMENT)).cells)
        assertEquals(
            columns + listOf(Cell.CATEGORY, Cell.URL, Cell.DUE_TEXT, Cell.ELIGIBILITY_TEXT, Cell.DOCUMENTS_TEXT, Cell.PROGRESS, Cell.PRIORITY),
            formOf(create(OPPORTUNITY)).cells,
        )
        assertEquals(columns + listOf(Cell.SCOPE_TEXT, Cell.PRIORITY), formOf(create(EXAM)).cells)
        assertEquals(columns, formOf(create(NOTE)).cells)
    }

    @Test
    fun `a choice field goes out as its contract name`() {
        val edits = formOf(create(ASSIGNMENT)).okEdits(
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
            form.okEdits(mapOf(Cell.DUE_AT to CellValue.When(LocalDate.parse("2026-03-30"), LocalTime.parse("23:59")))),
        )
        assertThrows(IllegalArgumentException::class.java) { form.okEdits(mapOf(Cell.TITLE to CellValue.Text("과제 2"))) }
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
        assertNull(form.okEdits(emptyMap()))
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
            form.okEdits(mapOf(Cell.DUE_AT to CellValue.When(LocalDate.parse("2026-03-17"), LocalTime.parse("09:30")))),
        )
    }

    @Test
    fun `turning all-day on sends every date as a local date, the ones not changed too`() {
        val form = formOf(create(ASSIGNMENT))

        val edits = form.okEdits(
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
        assertNull(form.okEdits(mapOf(Cell.ALL_DAY to CellValue.Flag(true))))
        assertEquals(
            buildJsonObject {
                putJsonObject("starts_at") {
                    put("date", "2026-05-16")
                    put("tz", "Asia/Seoul")
                }
            },
            form.okEdits(mapOf(Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-05-16"), LocalTime.parse("10:00")))),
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
            form.okEdits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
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
            form.okEdits(mapOf(Cell.DUE_AT to CellValue.When(LocalDate.parse("2026-03-30"), LocalTime.MIDNIGHT))),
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
            form.okEdits(mapOf(Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-05-16"), LocalTime.MIDNIGHT))),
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
            form.okEdits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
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
            form.okEdits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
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
            form.okEdits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
        )
    }

    @Test
    fun `what a cell holds unchanged is what goes out of it, all-day on or off`() {
        val form = formOf(
            create(
                """{"kind":"event","title":"개교기념일","starts_at":{"date":"2026-05-15","tz":"Asia/Seoul"},
                    "ends_at":{"date":"2026-05-15","tz":"Asia/Seoul"},"all_day":true,"fields":{}}""",
            ),
        )

        assertEquals(CellValue.When(LocalDate.of(2026, 5, 15), LocalTime.MIDNIGHT), form.held(Cell.ENDS_AT, allDay = true))
        assertEquals(CellValue.When(LocalDate.of(2026, 5, 16), LocalTime.MIDNIGHT), form.held(Cell.ENDS_AT, allDay = false))
        assertEquals(CellValue.Flag(false), form.held(Cell.ALL_DAY, allDay = false))
        assertEquals(form.proposed(Cell.TITLE), form.held(Cell.TITLE, allDay = false))
        assertEquals(
            form.okEdits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
            form.okEdits(mapOf(Cell.ALL_DAY to CellValue.Flag(false), Cell.ENDS_AT to form.held(Cell.ENDS_AT, allDay = false))),
        )
    }

    /** item.json: body is x-text, kept with LF line ends (E7). */
    @Test
    fun `a body goes out with LF line ends`() {
        val edits = formOf(create(EVENT)).okEdits(mapOf(Cell.BODY to CellValue.Text("첫 줄\r\n둘째 줄\r셋째 줄")))

        assertEquals(JsonObject(mapOf("body" to JsonPrimitive("첫 줄\n둘째 줄\n셋째 줄"))), edits)
    }

    /** ECMA-262 WhiteSpace (Zs, U+0009, U+000B, U+000C, U+FEFF) and LineTerminator, which the contract's \s reads. */
    @Test
    fun `ECMA_SPACE is the set ECMA-262 reads as a space`() {
        val ecma = setOf(0x9, 0xA, 0xB, 0xC, 0xD, 0x2028, 0x2029, 0xFEFF)
        val set = Regex("[$ECMA_SPACE]")

        for (c in 0..0xFFFF) {
            val space = c in ecma || Character.getType(c) == Character.SPACE_SEPARATOR.toInt()
            assertEquals("U+%04X".format(c), space, set.matches(c.toChar().toString()))
        }
    }

    @Test
    fun `a url holding a zero width no-break space is invalid, as ECMA-262 reads it as a space`() {
        assertEquals(
            Edits.Invalid(Cell.URL, EditRule.URL),
            formOf(create(EVENT)).edits(mapOf(Cell.URL to CellValue.Text("https://club.example.invalid/a\uFEFFb"))),
        )
    }

    @Test
    fun `turning all-day off in a patch that moved the day keeps the day it proposed, at the time it had`() {
        val form = formOf(
            suggestion(
                "patch_item",
                """{"entity":"item","id":"$ITEM","set":{"all_day":{"from":null,"to":true},
                    "due_at":{"from":"2026-03-16T14:59:00.000Z","to":{"date":"2026-03-23","tz":"Asia/Seoul"}}}}""",
            ),
        )

        assertEquals(
            buildJsonObject {
                put("all_day", false)
                put("due_at", "2026-03-23T14:59:00.000Z")
            },
            form.okEdits(mapOf(Cell.ALL_DAY to CellValue.Flag(false))),
        )
    }

    /** item/item.json x-range-order on the patched row: the date outside set is the cached Item's. */
    @Test
    fun `a patch is judged on its Item's row, and within its set when the Item is not cached`() {
        val starts = suggestion(
            "patch_item",
            """{"entity":"item","id":"$ITEM","set":{"starts_at":{"from":"2026-03-09T01:00:00.000Z","to":"2026-03-09T01:30:00.000Z"}}}""",
        )
        val past = mapOf(Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-03-09"), LocalTime.parse("13:00")))

        assertEquals(Edits.Invalid(Cell.STARTS_AT, EditRule.RANGE_ORDER), formOf(starts, FAIR).edits(past))
        assertEquals(Edits.Ok(JsonObject(mapOf("starts_at" to JsonPrimitive("2026-03-09T04:00:00.000Z")))), formOf(starts).edits(past))

        val ends = suggestion(
            "patch_item",
            """{"entity":"item","id":"$ITEM","set":{"ends_at":{"from":"2026-03-09T03:00:00.000Z","to":"2026-03-09T04:00:00.000Z"}}}""",
        )
        val noon = mapOf(Cell.ENDS_AT to CellValue.When(LocalDate.parse("2026-03-09"), LocalTime.parse("12:00")))
        val before = mapOf(Cell.ENDS_AT to CellValue.When(LocalDate.parse("2026-03-09"), LocalTime.parse("09:00")))
        assertEquals(Edits.Ok(JsonObject(mapOf("ends_at" to JsonPrimitive("2026-03-09T03:00:00.000Z")))), formOf(ends, FAIR).edits(noon))
        assertEquals(Edits.Invalid(Cell.ENDS_AT, EditRule.RANGE_ORDER), formOf(ends, FAIR).edits(before))
        assertEquals(Edits.Ok(JsonObject(mapOf("ends_at" to JsonPrimitive("2026-03-09T00:00:00.000Z")))), formOf(ends).edits(before))
    }

    /** item/item.json dependentRequired on the patched row. */
    @Test
    fun `a patch giving an end to an Item with no start is invalid`() {
        val ends = suggestion(
            "patch_item",
            """{"entity":"item","id":"$ITEM","set":{"ends_at":{"from":null,"to":"2026-03-09T04:00:00.000Z"}}}""",
        )

        assertEquals(Edits.Invalid(Cell.ENDS_AT, EditRule.ENDS_NEED_START), formOf(ends, MEMO).edits(emptyMap()))
    }

    /** item/item.json dates_follow_all_day on the patched row: a date outside set keeps its shape. */
    @Test
    fun `a patch turning all-day on while its Item has a date outside set is invalid`() {
        val form = formOf(
            suggestion(
                "patch_item",
                """{"entity":"item","id":"$ITEM","set":{"all_day":{"from":null,"to":true},
                    "ends_at":{"from":"2026-03-09T03:00:00.000Z","to":{"date":"2026-03-09","tz":"Asia/Seoul"}}}}""",
            ),
            FAIR,
        )

        assertEquals(Edits.Invalid(Cell.ALL_DAY, EditRule.DATES_FOLLOW_ALL_DAY), form.edits(emptyMap()))
    }

    /** item/item.json x-range-order: of two dates changed together, the end is the one blamed. */
    @Test
    fun `an end and a start changed into the wrong order blame the end`() {
        val edits = formOf(create(EVENT_WITH_END)).edits(
            mapOf(
                Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-03-16"), LocalTime.parse("10:00")),
                Cell.ENDS_AT to CellValue.When(LocalDate.parse("2026-03-16"), LocalTime.parse("09:00")),
            ),
        )

        assertEquals(Edits.Invalid(Cell.ENDS_AT, EditRule.RANGE_ORDER), edits)
    }

    @Test
    fun `the rules edits judges are those the contract writes`() {
        val url = read("capture/capture.json").getValue("properties").jsonObject.getValue("url").jsonObject
        assertEquals(url.getValue("pattern").jsonPrimitive.content.replace("\\s", ECMA_SPACE), URL_PATTERN)
        assertEquals(read("common/open_name.json").getValue("pattern").jsonPrimitive.content, OPEN_NAME_PATTERN)
        val fields = schemas.resolve("item/fields").listFiles()!!.map { read("item/fields/${it.name}").getValue("properties").jsonObject }
        assertEquals(
            setOf("../../capture/capture.json#/properties/url"),
            fields.mapNotNull { it["url"]?.jsonObject?.getValue("\$ref")?.jsonPrimitive?.content }.toSet(),
        )
        assertEquals(
            setOf("../../common/open_name.json"),
            fields.mapNotNull { it["category"]?.jsonObject?.getValue("\$ref")?.jsonPrimitive?.content }.toSet(),
        )
        val item = read("item/item.json")
        assertEquals(wireJson.parseToJsonElement("""{"ends_at":["starts_at"]}"""), item.getValue("dependentRequired"))
        assertEquals(wireJson.parseToJsonElement("""[{"start":"starts_at","end":"ends_at"}]"""), item.getValue("x-range-order"))
    }

    /** capture/capture.json#/properties/url, which item/fields/<kind>.json url refers to: http(s), no whitespace. */
    @Test
    fun `a url the contract refuses is invalid, and one with spaces around it goes out trimmed`() {
        val form = formOf(create(EVENT))

        assertEquals(Edits.Invalid(Cell.URL, EditRule.URL), form.edits(mapOf(Cell.URL to CellValue.Text("example.com"))))
        assertEquals(Edits.Invalid(Cell.URL, EditRule.URL), form.edits(mapOf(Cell.URL to CellValue.Text("https://club.example.invalid/a b"))))
        assertEquals(Edits.Invalid(Cell.URL, EditRule.URL), form.edits(mapOf(Cell.URL to CellValue.Text("https://club.example.invalid/가\u3000나"))))
        assertEquals(
            Edits.Ok(JsonObject(mapOf("fields.url" to JsonPrimitive("https://club.example.invalid/fair")))),
            form.edits(mapOf(Cell.URL to CellValue.Text(" https://club.example.invalid/fair "))),
        )
    }

    /** item/item.json dependentRequired: ends_at needs starts_at. */
    @Test
    fun `an end without a start is invalid`() {
        val edits = formOf(create(NOTE)).edits(mapOf(Cell.ENDS_AT to CellValue.When(LocalDate.parse("2026-03-10"), LocalTime.parse("18:00"))))

        assertEquals(Edits.Invalid(Cell.ENDS_AT, EditRule.ENDS_NEED_START), edits)
    }

    /** item/item.json x-range-order: ends_at is not before starts_at; two local dates compare by their dates. */
    @Test
    fun `an end before its start is invalid, whichever of the two moved`() {
        val event = formOf(create(EVENT_WITH_END))

        assertEquals(
            Edits.Invalid(Cell.STARTS_AT, EditRule.RANGE_ORDER),
            event.edits(mapOf(Cell.STARTS_AT to CellValue.When(LocalDate.parse("2026-03-16"), LocalTime.parse("10:00")))),
        )
        assertEquals(
            Edits.Invalid(Cell.ENDS_AT, EditRule.RANGE_ORDER),
            event.edits(mapOf(Cell.ENDS_AT to CellValue.When(LocalDate.parse("2026-03-09"), LocalTime.parse("09:00")))),
        )
        assertEquals(
            Edits.Ok(JsonObject(mapOf("ends_at" to JsonPrimitive("2026-03-09T01:00:00.000Z")))),
            event.edits(mapOf(Cell.ENDS_AT to CellValue.When(LocalDate.parse("2026-03-09"), LocalTime.parse("10:00")))),
        )
        val allDay = formOf(
            create(
                """{"kind":"event","title":"학회","starts_at":{"date":"2026-05-15","tz":"America/New_York"},
                    "ends_at":{"date":"2026-05-16","tz":"Asia/Seoul"},"all_day":true,"fields":{}}""",
            ),
        )
        assertEquals(
            Edits.Ok(buildJsonObject { putJsonObject("ends_at") { put("date", "2026-05-15"); put("tz", "Asia/Seoul") } }),
            allDay.edits(mapOf(Cell.ENDS_AT to CellValue.When(LocalDate.parse("2026-05-15"), LocalTime.MIDNIGHT))),
        )
        assertEquals(
            Edits.Invalid(Cell.ENDS_AT, EditRule.RANGE_ORDER),
            allDay.edits(mapOf(Cell.ENDS_AT to CellValue.When(LocalDate.parse("2026-05-14"), LocalTime.MIDNIGHT))),
        )
    }

    /** common/open_name.json, which item/fields/<kind>.json category refers to (#64 decision 10). */
    @Test
    fun `a category is a slug, and one outside the examples is kept as it is`() {
        val form = formOf(create("""{"kind":"event","title":"로봇 동아리 모임","fields":{"category":"robotics_club"}}"""))

        assertEquals(CellValue.Text("robotics_club"), form.proposed(Cell.CATEGORY))
        assertEquals(Edits.Ok(null), form.edits(mapOf(Cell.CATEGORY to CellValue.Text("robotics_club"))))
        assertEquals(Edits.Invalid(Cell.CATEGORY, EditRule.OPEN_NAME), form.edits(mapOf(Cell.CATEGORY to CellValue.Text("세미나"))))
        assertEquals(Edits.Invalid(Cell.CATEGORY, EditRule.OPEN_NAME), form.edits(mapOf(Cell.CATEGORY to CellValue.Text("Seminar"))))
        assertEquals(
            Edits.Ok(JsonObject(mapOf("fields.category" to JsonPrimitive("seminar")))),
            form.edits(mapOf(Cell.CATEGORY to CellValue.Text("seminar"))),
        )
    }

    @Test
    fun `a value of the wrong type for its cell is refused`() {
        val form = formOf(create(EVENT))

        assertThrows(IllegalArgumentException::class.java) { form.okEdits(mapOf(Cell.TITLE to CellValue.Flag(true))) }
        assertThrows(IllegalArgumentException::class.java) {
            form.okEdits(mapOf(Cell.STARTS_AT to CellValue.Text("2026-03-09")))
        }
    }

    private val schemas = File(checkNotNull(System.getProperty("campuslife.contract.schemas")) { "the build sets campuslife.contract.schemas" })

    private fun read(path: String): JsonObject = wireJson.parseToJsonElement(schemas.resolve(path).canonicalFile.readText()).jsonObject

    private fun formOf(suggestion: Suggestion, item: String? = null): AcceptForm =
        AcceptForm.of(suggestion, seoul, item?.let { wireJson.parseToJsonElement(it).jsonObject })!!

    private fun AcceptForm.okEdits(changes: Map<Cell, CellValue>): JsonObject? = when (val edits = edits(changes)) {
        is Edits.Ok -> edits.edits
        is Edits.Invalid -> throw AssertionError("expected edits, got $edits")
    }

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
        /** The cached Item a patch of [ITEM] changes: an event from 10:00 to 12:00 Seoul time. */
        const val FAIR =
            """{"id":"$ITEM","kind":"event","schema_version":1,"title":"동아리 박람회","starts_at":"2026-03-09T01:00:00.000Z",
                "ends_at":"2026-03-09T03:00:00.000Z","fields":{},"rev":1}"""
        const val MEMO = """{"id":"$ITEM","kind":"note","schema_version":1,"title":"메모","fields":{},"rev":1}"""
        const val EVENT_WITH_END =
            """{"kind":"event","title":"동아리 박람회","starts_at":"2026-03-09T01:00:00.000Z","ends_at":"2026-03-09T03:00:00.000Z","fields":{}}"""
        const val OPPORTUNITY = """{"kind":"opportunity","title":"교환학생 모집","fields":{"category":"exchange"}}"""
        const val EXAM = """{"kind":"exam","title":"중간고사","fields":{"course_id":"6ba7b810-9dad-41d1-80b4-00c04fd430c8"}}"""
        const val NOTE = """{"kind":"note","title":"메모","fields":{}}"""
    }
}
