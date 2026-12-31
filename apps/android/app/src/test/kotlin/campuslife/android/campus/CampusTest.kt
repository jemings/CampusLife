package campuslife.android.campus

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.hold
import campuslife.android.data.memoryDatabase
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.CreateItem
import campuslife.wire.Delete
import campuslife.wire.Item
import campuslife.wire.ItemKind
import campuslife.wire.LectureSessionFields
import campuslife.wire.LocalDay
import campuslife.wire.LocalTimeRule
import campuslife.wire.Mutation
import campuslife.wire.Patch
import campuslife.wire.Seen
import campuslife.wire.Semester
import campuslife.wire.SetEntry
import campuslife.wire.TermFields
import campuslife.wire.wireJson
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CampusTest {
    private val db = memoryDatabase()
    private val campus = Campus(UserData(db))

    @After
    fun close() = db.close()

    @Test
    fun `a term is a create, an edit and a delete, and shows typed between them`() {
        val id = campus.addTerm("2026년 1학기", SPRING)
        val made = Campus.Term(id, "2026년 1학기", SPRING, mark = UserData.Mark(newest = db.outbox().all().single().mutationId))
        assertEquals(listOf(made), timetable().terms)
        assertEquals(ItemKind.TERM to SPRING.toJson(), (sent().single() as CreateItem).data.let { it.kind to it.fields })

        val later = SPRING.copy(endsOn = LocalDay(LocalDate.of(2026, 6, 26), SEOUL))
        campus.editTerm(termShown(id), "2026년 1학기", later)
        assertEquals(later, timetable().terms.single().fields)
        assertEquals(setOf("fields.ends_on"), (sent().last() as Patch).set.keys)

        campus.remove(id)
        assertEquals(emptyList<Campus.Term>(), timetable().terms)
        assertEquals(id, (sent().last() as Delete).id)
    }

    @Test
    fun `a course edit sets what changed and clears what was cleared`() {
        val id = made(
            ItemKind.COURSE,
            "자료구조",
            JsonObject(mapOf("room" to JsonPrimitive("공학관 301"), "instructor" to JsonPrimitive("김교수"))),
        )

        campus.editCourse(courseShown(id), "자료구조", CourseFields(room = "공학관 302"))

        assertEquals(
            mapOf<String, JsonElement>("fields.room" to JsonPrimitive("공학관 302"), "fields.instructor" to JsonNull),
            (sent().single() as Patch).set.mapValues { it.value.to },
        )
        assertEquals(CourseFields(room = "공학관 302"), timetable().courses.single().fields)
    }

    @Test
    fun `the timetable lists terms latest first and courses by title, and no other kind`() {
        val spring = campus.addTerm("1학기", SPRING)
        val fall = campus.addTerm("2학기", FALL)
        val os = campus.addCourse("운영체제", CourseFields(termId = fall))
        val ds = campus.addCourse("자료구조", CourseFields(termId = spring, scheduleSlots = listOf(SLOT)))
        campus.sessionFor(ds, LocalDay(LocalDate.of(2026, 3, 2), SEOUL))

        val shown = timetable()

        assertEquals(listOf(fall, spring), shown.terms.map { it.id })
        assertEquals(listOf(os, ds), shown.courses.map { it.id })
        assertEquals(listOf(SLOT), shown.courses.last().fields.scheduleSlots)
    }

    @Test
    fun `a value the contract refuses is refused before anything is stored`() {
        val course = campus.addCourse("자료구조", CourseFields())
        val term = campus.addTerm("1학기", SPRING)
        val queued = sent().size
        val refused: List<() -> Unit> = listOf(
            { campus.addTerm("", SPRING) },
            { campus.addTerm("1학기", SPRING.copy(year = 0)) },
            { campus.addTerm("1학기", SPRING.copy(endsOn = LocalDay(LocalDate.of(2026, 3, 1), SEOUL))) },
            { campus.addTerm("1학기", SPRING.copy(endsOn = LocalDay(LocalDate.of(2026, 6, 19), "Mars/Base"))) },
            { campus.addTerm("1학기", SPRING.copy(startsOn = LocalDay(LocalDate.of(0, 3, 2), SEOUL))) },
            { campus.addTerm("1학기", SPRING.copy(endsOn = LocalDay(LocalDate.of(10000, 1, 1), SEOUL))) },
            { campus.addCourse("자료구조", CourseFields(termId = "not-a-uuid")) },
            { campus.addCourse("자료구조", CourseFields(termId = term.uppercase())) },
            { campus.editTerm(termShown(term), "1학기", SPRING.copy(startsOn = LocalDay(LocalDate.of(2026, 3, 2), "Mars/Base"))) },
            { campus.addCourse(" ", CourseFields()) },
            { campus.addCourse("자료구조", CourseFields(instructor = "")) },
            { campus.addCourse("자료구조", CourseFields(room = "")) },
            { campus.addCourse("자료구조", CourseFields(credits = BigDecimal("99.5"))) },
            { campus.addCourse("자료구조", CourseFields(credits = BigDecimal("-1"))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(weekdays = emptyList())))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(weekdays = listOf(1, 1))))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(weekdays = listOf(8))))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(end = SLOT.start)))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(untilDate = LocalDate.of(2026, 3, 1))))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(tz = "Asia/Nowhere")))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(tz = "UTC")))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(fromDate = LocalDate.of(0, 3, 2))))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(untilDate = LocalDate.of(10000, 1, 1))))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(start = LocalTime.of(9, 0, 30))))) },
            { campus.editCourse(courseShown(course), "자료구조", CourseFields(scheduleSlots = listOf(SLOT.copy(end = LocalTime.of(10, 15, 0, 1))))) },
        )

        refused.forEachIndexed { index, write -> assertThrows("$index", IllegalArgumentException::class.java) { write() } }

        assertEquals(queued, sent().size)
    }

    @Test
    fun `a course's session on a day is found again, and another day makes another`() {
        val course = campus.addCourse("자료구조", CourseFields())
        val monday = LocalDay(LocalDate.of(2026, 3, 2), SEOUL)

        val first = campus.sessionFor(course, monday)
        assertEquals(first, campus.sessionFor(course, monday))
        val tuesday = campus.sessionFor(course, monday.copy(date = LocalDate.of(2026, 3, 3)))

        assertNotEquals(first, tuesday)
        val creates = sent().filterIsInstance<CreateItem>().drop(1)
        assertEquals(listOf(first, tuesday), creates.map { it.id })
        assertEquals(ItemKind.LECTURE_SESSION, creates.first().data.kind)
        assertEquals("자료구조 2026-03-02", creates.first().data.title)
        assertEquals(LectureSessionFields(course, monday), creates.first().data.typedFields())
    }

    @Test
    fun `a session made elsewhere is found, and one of another course is not`() {
        val course = made(ItemKind.COURSE, "자료구조", CourseFields().toJson())
        val other = made(ItemKind.COURSE, "운영체제", CourseFields().toJson())
        val monday = LocalDay(LocalDate.of(2026, 3, 2), SEOUL)
        val hubs = made(ItemKind.LECTURE_SESSION, "자료구조 3/2", LectureSessionFields(course, monday).toJson())

        assertEquals(hubs, campus.sessionFor(course, monday))
        assertNotEquals(hubs, campus.sessionFor(other, monday))
        assertEquals(1, sent().size)
    }

    @Test
    fun `an edit writes only the members that changed, and one that changes nothing writes nothing`() {
        val id = campus.addCourse(
            "자료구조",
            CourseFields(room = "공학관 301", defaultCloudPolicy = CloudPolicy.BLOCKED, confirmEachSend = true, scheduleSlots = listOf(SLOT)),
        )
        val term = campus.addTerm("1학기", SPRING)
        val queued = sent().size

        campus.editCourse(courseShown(id), "자료구조", courseShown(id).fields)
        campus.editTerm(termShown(term), "1학기", SPRING)
        assertEquals(queued, sent().size)

        campus.editCourse(courseShown(id), "자료구조", courseShown(id).fields.copy(room = "공학관 302"))
        assertEquals(setOf("fields.room"), (sent().last() as Patch).set.keys)
    }

    @Test
    fun `a session on a day the contract refuses is refused`() {
        val course = campus.addCourse("자료구조", CourseFields())
        val queued = sent().size

        for (day in listOf(LocalDay(LocalDate.of(2026, 3, 2), "Mars/Base"), LocalDay(LocalDate.of(0, 3, 2), SEOUL))) {
            assertThrows(IllegalArgumentException::class.java) { campus.sessionFor(course, day) }
        }
        assertEquals(queued, sent().size)
    }

    @Test
    fun `an edit begun before another write changes only what the user changed`() {
        val id = made(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        val before = courseShown(id)
        elsewhere(id, ItemKind.COURSE, "자료구조(영강)", JsonObject(mapOf("room" to JsonPrimitive("공학관 303"))))

        campus.editCourse(before, "자료구조", before.fields.copy(instructor = "김교수"))

        assertEquals(setOf("fields.instructor"), (sent().single() as Patch).set.keys)
        assertEquals("자료구조(영강)" to "공학관 303", timetable().courses.single().let { it.title to it.fields.room })
    }

    @Test
    fun `an edit begun before another write goes over the value the user saw`() {
        val id = made(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        val before = courseShown(id)
        elsewhere(id, ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 303"))))

        campus.editCourse(before, "자료구조", before.fields.copy(room = "공학관 302"))

        assertEquals(Seen.Value(JsonPrimitive("공학관 301")), (sent().single() as Patch).set.getValue("fields.room").seen)
    }

    @Test
    fun `a title edit begun before another write goes over the title the user saw`() {
        val id = made(ItemKind.COURSE, "자료구조", JsonObject(emptyMap()))
        val before = courseShown(id)
        elsewhere(id, ItemKind.COURSE, "자료구조(영강)", JsonObject(emptyMap()))

        campus.editCourse(before, "자료구조 2", before.fields)

        assertEquals(Seen.Value(JsonPrimitive("자료구조")), (sent().single() as Patch).set.getValue("title").seen)
    }

    @Test
    fun `a second edit begun on the same drawing goes over the first, this device's own`() {
        val id = made(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        val before = courseShown(id)

        campus.editCourse(before, "자료구조 2", before.fields.copy(room = "공학관 302"))
        campus.editCourse(before, "자료구조 3", before.fields.copy(room = "공학관 303"))

        val second = (sent().last() as Patch).set
        assertEquals(SetEntry(Seen.Value(JsonPrimitive("공학관 302")), JsonPrimitive("공학관 303")), second["fields.room"])
        assertEquals(SetEntry(Seen.Value(JsonPrimitive("자료구조 2")), JsonPrimitive("자료구조 3")), second["title"])
    }

    @Test
    fun `a second edit does not go over what another device wrote after the first`() {
        val id = made(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        val before = courseShown(id)
        campus.editCourse(before, "자료구조", CourseFields(room = "공학관 302"))
        elsewhere(id, ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 305"))))

        campus.editCourse(before, "자료구조", CourseFields(room = "공학관 303"))

        assertEquals(Seen.Value(JsonPrimitive("공학관 302")), (sent().last() as Patch).set.getValue("fields.room").seen)
    }

    @Test
    fun `a session needs a course that is shown`() {
        val term = campus.addTerm("1학기", SPRING)

        for (id in listOf(term, UUID.randomUUID().toString())) {
            assertThrows(IllegalArgumentException::class.java) { campus.sessionFor(id, LocalDay(LocalDate.of(2026, 3, 2), SEOUL)) }
        }
    }

    private fun timetable(): Campus.Timetable = runBlocking { campus.observe().first() }

    private fun termShown(id: String): Campus.Term = timetable().terms.single { it.id == id }

    private fun courseShown(id: String): Campus.Course = timetable().courses.single { it.id == id }

    private fun sent(): List<Mutation> = db.applied()

    /** An Item another device made. */
    private fun made(kind: ItemKind, title: String, fields: JsonObject): String =
        UUID.randomUUID().toString().also { elsewhere(it, kind, title, fields) }

    /** Another device's write of [id]. */
    private fun elsewhere(id: String, kind: ItemKind, title: String, fields: JsonObject) {
        db.hold(wireJson.encodeToString(Item.serializer(), Item(id = id, kind = kind, schemaVersion = 1, title = title, fields = fields, rev = 1)))
    }

    private companion object {
        const val SEOUL = "Asia/Seoul"
        val SPRING = TermFields(
            2026,
            Semester.FIRST,
            LocalDay(LocalDate.of(2026, 3, 2), SEOUL),
            LocalDay(LocalDate.of(2026, 6, 19), SEOUL),
        )
        val FALL = TermFields(
            2026,
            Semester.SECOND,
            LocalDay(LocalDate.of(2026, 9, 1), SEOUL),
            LocalDay(LocalDate.of(2026, 12, 18), SEOUL),
        )
        val SLOT = LocalTimeRule(
            weekdays = listOf(1, 3),
            start = LocalTime.of(9, 0),
            end = LocalTime.of(10, 15),
            tz = SEOUL,
            fromDate = LocalDate.of(2026, 3, 2),
            untilDate = LocalDate.of(2026, 6, 19),
        )
    }
}
