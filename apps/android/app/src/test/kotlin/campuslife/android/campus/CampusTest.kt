package campuslife.android.campus

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.BlobFiles
import campuslife.android.data.HubCopies
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.SyncMeta
import campuslife.android.data.SyncStore
import campuslife.android.data.UserData
import campuslife.wire.Change
import campuslife.wire.CloudPolicy
import campuslife.wire.ChangesPage
import campuslife.wire.CourseFields
import campuslife.wire.CreateItem
import campuslife.wire.Delete
import campuslife.wire.EntityName
import campuslife.wire.Item
import campuslife.wire.ItemKind
import campuslife.wire.LectureSessionFields
import campuslife.wire.LocalDay
import campuslife.wire.LocalTimeRule
import campuslife.wire.Mutation
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.RejectReason
import campuslife.wire.Seen
import campuslife.wire.Semester
import campuslife.wire.SetEntry
import campuslife.wire.TermFields
import campuslife.wire.wireJson
import java.io.File
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CampusTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clock = Clock.fixed(Instant.parse("2026-03-02T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var db: CampusLifeDatabase
    private lateinit var sync: SyncStore
    private lateinit var campus: Campus
    private var rev = 0L

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.syncMeta().put(SyncMeta(hubId = HUB, epoch = EPOCH, cursor = 0))
        sync = SyncStore(db, BlobFiles(folder.newFolder("blobs")), clock, HubCopies(folder.newFolder(), clock))
        campus = Campus(UserData(db))
    }

    @After
    fun close() = db.close()

    @Test
    fun `a term goes out as a create, an edit and a delete, and shows typed between them`() {
        val id = campus.addTerm("2026년 1학기", SPRING)
        val made = Campus.Term(id, "2026년 1학기", SPRING, pending = true, mark = UserData.Mark(newest = sync.nextBatch().single().mutationId))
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
    fun `a course edit sets what changed, clears what was cleared, and keeps members this build does not know`() {
        val id = pulled(
            ItemKind.COURSE,
            "자료구조",
            JsonObject(mapOf("room" to JsonPrimitive("공학관 301"), "instructor" to JsonPrimitive("김교수"), "seat_map" to JsonPrimitive("A"))),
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
    fun `a value the contract refuses is refused before anything is queued`() {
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
    fun `a session the Hub sent is found, and one of another course is not`() {
        val course = pulled(ItemKind.COURSE, "자료구조", CourseFields().toJson())
        val other = pulled(ItemKind.COURSE, "운영체제", CourseFields().toJson())
        val monday = LocalDay(LocalDate.of(2026, 3, 2), SEOUL)
        val hubs = pulled(ItemKind.LECTURE_SESSION, "자료구조 3/2", LectureSessionFields(course, monday).toJson())

        assertEquals(hubs, campus.sessionFor(course, monday))
        assertNotEquals(hubs, campus.sessionFor(other, monday))
        assertEquals(1, sent().size)
    }

    @Test
    fun `an edit sends only the members that changed, and one that changes nothing queues nothing`() {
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
    fun `an edit begun before a pull sends only what the user changed`() {
        val id = pulled(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        val before = courseShown(id)
        pulledAgain(id, ItemKind.COURSE, "자료구조(영강)", JsonObject(mapOf("room" to JsonPrimitive("공학관 303"))))

        campus.editCourse(before, "자료구조", before.fields.copy(instructor = "김교수"))

        assertEquals(setOf("fields.instructor"), (sent().single() as Patch).set.keys)
        assertEquals("자료구조(영강)" to "공학관 303", timetable().courses.single().let { it.title to it.fields.room })
    }

    @Test
    fun `an edit begun before a pull checks the Hub against the value the user saw`() {
        val id = pulled(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        val before = courseShown(id)
        pulledAgain(id, ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 303"))))

        campus.editCourse(before, "자료구조", before.fields.copy(room = "공학관 302"))

        assertEquals(Seen.Value(JsonPrimitive("공학관 301")), (sent().single() as Patch).set.getValue("fields.room").seen)
    }

    @Test
    fun `a title edit begun before a pull checks the Hub against the title the user saw`() {
        val id = pulled(ItemKind.COURSE, "자료구조", JsonObject(emptyMap()))
        val before = courseShown(id)
        pulledAgain(id, ItemKind.COURSE, "자료구조(영강)", JsonObject(emptyMap()))

        campus.editCourse(before, "자료구조 2", before.fields)

        assertEquals(Seen.Value(JsonPrimitive("자료구조")), (sent().single() as Patch).set.getValue("title").seen)
    }

    @Test
    fun `a second edit begun on the same drawing goes over the first, this device's own`() {
        val id = pulled(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        val before = courseShown(id)

        campus.editCourse(before, "자료구조 2", before.fields.copy(room = "공학관 302"))
        campus.editCourse(before, "자료구조 3", before.fields.copy(room = "공학관 303"))

        val second = (sent().last() as Patch).set
        assertEquals(SetEntry(Seen.Value(JsonPrimitive("공학관 302")), JsonPrimitive("공학관 303")), second["fields.room"])
        assertEquals(SetEntry(Seen.Value(JsonPrimitive("자료구조 2")), JsonPrimitive("자료구조 3")), second["title"])
    }

    @Test
    fun `an edit begun on one the Hub then refused goes over what the Hub has`() {
        val id = pulled(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        campus.editCourse(courseShown(id), "자료구조", CourseFields(room = "공학관 302"))
        val before = courseShown(id)
        answer(MutationOutcome.REJECTED)

        campus.editCourse(before, "자료구조", CourseFields(room = "공학관 303"))

        assertEquals(
            SetEntry(Seen.Value(JsonPrimitive("공학관 301")), JsonPrimitive("공학관 303")),
            (sent().single() as Patch).set["fields.room"],
        )
    }

    @Test
    fun `a second edit does not go over what another device wrote after the first`() {
        val id = pulled(ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 301"))))
        val before = courseShown(id)
        campus.editCourse(before, "자료구조", CourseFields(room = "공학관 302"))
        answer(MutationOutcome.APPLIED)
        pulledAgain(id, ItemKind.COURSE, "자료구조", JsonObject(mapOf("room" to JsonPrimitive("공학관 305"))))

        campus.editCourse(before, "자료구조", CourseFields(room = "공학관 303"))

        assertEquals(Seen.Value(JsonPrimitive("공학관 302")), (sent().single() as Patch).set.getValue("fields.room").seen)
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

    private fun sent(): List<Mutation> = sync.nextBatch().map { wireJson.decodeFromString(MutationSerializer, it.body) }

    /** Answers the one Mutation waiting. */
    private fun answer(outcome: MutationOutcome) {
        val reason = if (outcome == MutationOutcome.REJECTED) RejectReason.SCHEMA else null
        sync.onResults(listOf(MutationResult(sync.nextBatch().single().mutationId, outcome, reason = reason)))
    }

    /** An Item the Hub sent in a pull. */
    private fun pulled(kind: ItemKind, title: String, fields: JsonObject): String {
        val id = UUID.randomUUID().toString()
        rev += 1
        val row = Item(id = id, kind = kind, schemaVersion = 1, title = title, fields = fields, rev = rev)
        val change = Change(EntityName.ITEM, id, rev, false, wireJson.encodeToJsonElement(Item.serializer(), row).jsonObject)
        sync.beginPull()
        sync.applyPage(ChangesPage(hubId = HUB, epoch = EPOCH, changes = listOf(change), nextSince = rev, hasMore = false))
        return id
    }

    /** The Hub sending [id] again at a later rev. */
    private fun pulledAgain(id: String, kind: ItemKind, title: String, fields: JsonObject) {
        rev += 1
        val row = Item(id = id, kind = kind, schemaVersion = 1, title = title, fields = fields, rev = rev)
        val change = Change(EntityName.ITEM, id, rev, false, wireJson.encodeToJsonElement(Item.serializer(), row).jsonObject)
        sync.beginPull()
        sync.applyPage(ChangesPage(hubId = HUB, epoch = EPOCH, changes = listOf(change), nextSince = rev, hasMore = false))
    }

    private companion object {
        const val HUB = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val EPOCH = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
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
