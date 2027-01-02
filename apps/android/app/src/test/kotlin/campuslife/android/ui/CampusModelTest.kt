package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.alarm.AlarmSettings
import campuslife.android.alarm.ClassAlarms
import campuslife.android.campus.Campus
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.everything
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.CreateItem
import campuslife.wire.LocalDay
import campuslife.wire.LocalTimeRule
import campuslife.wire.Semester
import campuslife.wire.TermFields
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CampusModelTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ModelStore
    private val db: CampusLifeDatabase get() = store.db
    private lateinit var campus: Campus
    private lateinit var settings: AlarmSettings
    private lateinit var model: CampusModel
    private var replans = 0
    private val thrown = mutableListOf<Pair<String, String>>()

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        campus = Campus(UserData(db))
        settings = AlarmSettings(context.getSharedPreferences("campus-model-test", Context.MODE_PRIVATE))
        model = CampusModel(campus, settings, { replans++ }, store.scope(), thrown = { id, title -> thrown += id to title })
    }

    @After
    fun close() {
        store.close()
    }

    @Test
    fun `a course typed with its slots is saved as typed fields, blank text left out`() {
        model.saveCourse(null, COURSE)

        val saved = shown().courses.single()
        assertEquals("자료구조" to DS, saved.title to saved.fields)
        assertEquals(CampusModel.Notice.SAVED, notice())
        val draft = CourseDraft.of(saved)
        assertEquals(saved, draft.original)
        assertEquals(COURSE.copy(slots = COURSE.slots.map { it.copy(tz = "Asia/Seoul", shownOrder = listOf(1, 3)) }), draft.copy(original = null))
    }

    @Test
    fun `a term typed is saved in the display zone, and saving it again edits the same term`() {
        model.saveTerm(null, TERM)
        val id = shown().terms.single().id
        assertEquals(SPRING, shown().terms.single().fields)

        model.saveTerm(id, TermDraft.of(shown().terms.single()).copy(endsOn = "2026-06-26"))

        val edited = shown().terms.single()
        assertEquals(id to LocalDate.of(2026, 6, 26), edited.id to edited.fields.endsOn.date)
        assertEquals(TERM.copy(endsOn = "2026-06-26"), TermDraft.of(edited).copy(original = null))
    }

    @Test
    fun `text that does not read leaves a notice and writes nothing`() {
        val slot = COURSE.slots.single()
        val cases = listOf(
            { model.saveTerm(null, TERM.copy(title = " ")) } to CampusModel.Notice.NO_TITLE,
            { model.saveTerm(null, TERM.copy(year = "이천이십육")) } to CampusModel.Notice.BAD_YEAR,
            { model.saveTerm(null, TERM.copy(startsOn = "2026-3-2")) } to CampusModel.Notice.BAD_DATE,
            { model.saveTerm(null, TERM.copy(endsOn = "2026-02-30")) } to CampusModel.Notice.BAD_DATE,
            { model.saveTerm(null, TERM.copy(endsOn = "2026-03-01")) } to CampusModel.Notice.REFUSED,
            { model.saveCourse(null, COURSE.copy(title = "")) } to CampusModel.Notice.NO_TITLE,
            { model.saveCourse(null, COURSE.copy(title = "가".repeat(100_001))) } to CampusModel.Notice.TOO_LONG,
            { model.saveCourse(null, COURSE.copy(instructor = "가".repeat(100_001))) } to CampusModel.Notice.TOO_LONG,
            { model.saveCourse(null, COURSE.copy(room = "가".repeat(100_001))) } to CampusModel.Notice.TOO_LONG,
            { model.saveCourse(null, COURSE.copy(credits = "셋")) } to CampusModel.Notice.BAD_CREDITS,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(start = "9:00")))) } to CampusModel.Notice.BAD_TIME,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(end = "24:00")))) } to CampusModel.Notice.BAD_TIME,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(until = "6/19")))) } to CampusModel.Notice.BAD_DATE,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(weekdays = emptySet())))) } to CampusModel.Notice.NO_WEEKDAY,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(end = "08:00")))) } to CampusModel.Notice.REFUSED,
        )

        for ((save, notice) in cases) {
            save()
            assertEquals(notice, notice())
        }
        assertEquals(Campus.Timetable(emptyList(), emptyList()), runBlocking { campus.observe().first() })
    }

    @Test
    fun `removing takes it off what is shown, and says what went to the trash`() {
        model.saveCourse(null, COURSE)

        val course = shown().courses.single()

        model.edit(CampusModel.Editing.Course(course.id, CourseDraft.of(course)))
        model.type(CampusModel.Editing.Course(course.id, CourseDraft.of(course).copy(title = "저장하지 않은 이름")))
        model.remove()

        assertNull(notice())
        assertEquals(listOf(course.id to course.title), thrown)
        assertEquals(emptyList<Campus.Course>(), runBlocking { campus.observe().first() }.courses)
    }

    @Test
    fun `the pre-class setting is kept and the alarms are planned again`() {
        assertEquals(ClassAlarms(), model.classAlarms())

        model.setClassAlarms(ClassAlarms(enabled = true, leadMinutes = 5))

        assertEquals(ClassAlarms(enabled = true, leadMinutes = 5), settings.classAlarms())
        assertEquals(1, replans)
    }

    @Test
    fun `the timetable the screen shows follows the store`() {
        model.saveCourse(null, COURSE)

        val shown = runBlocking { withTimeout(5_000) { model.timetable.first { it.courses.isNotEmpty() } } }

        assertEquals(listOf("자료구조"), shown.courses.map { it.title })
    }

    @Test
    fun `saving a course with only its room changed keeps its policy, its confirmation and its slots' zone`() {
        val nyc = LocalTimeRule(listOf(1), LocalTime.of(9, 0), LocalTime.of(10, 0), "America/New_York", LocalDate.of(2026, 3, 2), LocalDate.of(2026, 6, 19))
        val id = campus.addCourse("자료구조", CourseFields(scheduleSlots = listOf(nyc), defaultCloudPolicy = CloudPolicy.BLOCKED, confirmEachSend = true))

        model.saveCourse(id, CourseDraft.of(shown().courses.single()).copy(room = "공학관 302"))

        val after = shown().courses.single().fields
        assertEquals("공학관 302", after.room)
        assertEquals(CloudPolicy.BLOCKED, after.defaultCloudPolicy)
        assertEquals(true, after.confirmEachSend)
        assertEquals(listOf(nyc), after.scheduleSlots)
    }

    @Test
    fun `saving a term keeps the zone of its dates`() {
        val ny = TermFields(2026, Semester.SECOND, LocalDay(LocalDate.of(2026, 9, 1), "America/New_York"), LocalDay(LocalDate.of(2026, 12, 18), "America/New_York"))
        val id = campus.addTerm("Fall", ny)

        model.saveTerm(id, TermDraft.of(shown().terms.single()).copy(title = "Fall 2026"))

        assertEquals(CampusModel.Notice.SAVED, notice())
        assertEquals("Fall 2026" to ny, shown().terms.single().let { it.title to it.fields })
    }

    @Test
    fun `turning a weekday off and on again queues nothing`() {
        campus.addCourse("자료구조", DS)
        val queued = written()
        val draft = CourseDraft.of(shown().courses.single())
        val slot = draft.slots.single()
        val d = slot.weekdays.min()

        model.saveCourse(shown().courses.single().id, draft.copy(slots = listOf(slot.copy(weekdays = slot.weekdays - d + d))))

        assertEquals(queued, written())
    }

    @Test
    fun `weekdays another device wrote out of order stay so when nothing about them changes`() {
        campus.addCourse("자료구조", DS.copy(scheduleSlots = DS.scheduleSlots!!.map { it.copy(weekdays = listOf(3, 1)) }))
        val queued = written()

        model.saveCourse(shown().courses.single().id, CourseDraft.of(shown().courses.single()))

        assertEquals(queued, written())
    }

    @Test
    fun `two slots on the same days keep each its own order`() {
        val morning = DS.scheduleSlots!!.single()
        val lab = morning.copy(start = LocalTime.of(14, 0), end = LocalTime.of(15, 0))
        campus.addCourse("자료구조", DS.copy(scheduleSlots = listOf(morning.copy(weekdays = listOf(3, 1)), lab.copy(weekdays = listOf(1, 3)))))
        val queued = written()

        model.saveCourse(shown().courses.single().id, CourseDraft.of(shown().courses.single()))

        assertEquals(queued, written())
    }

    @Test
    fun `a new slot goes Monday first even beside a slot on the same days in another order`() {
        campus.addCourse("자료구조", DS.copy(scheduleSlots = DS.scheduleSlots!!.map { it.copy(weekdays = listOf(3, 1)) }))
        val draft = CourseDraft.of(shown().courses.single())
        val lab = SlotDraft(linkedSetOf(3, 1), "14:00", "15:00", "2026-03-02", "2026-06-19")

        model.saveCourse(shown().courses.single().id, draft.copy(slots = draft.slots + lab))

        assertEquals(listOf(listOf(3, 1), listOf(1, 3)), shown().courses.single().fields.scheduleSlots!!.map { it.weekdays })
    }

    @Test
    fun `weekdays typed in any order are saved in order`() {
        model.saveCourse(null, COURSE.copy(slots = COURSE.slots.map { it.copy(weekdays = linkedSetOf(5, 1, 3)) }))

        assertEquals(listOf(1, 3, 5), shown().courses.single().fields.scheduleSlots!!.single().weekdays)
    }

    @Test
    fun `saving what is shown without a change queues nothing`() {
        campus.addCourse("자료구조", CourseFields(room = "공학관 301", defaultCloudPolicy = CloudPolicy.BLOCKED, scheduleSlots = DS.scheduleSlots))
        campus.addTerm("2026년 1학기", SPRING)
        val queued = written()

        model.saveCourse(shown().courses.single().id, CourseDraft.of(shown().courses.single()))
        model.saveTerm(shown().terms.single().id, TermDraft.of(shown().terms.single()))

        assertEquals(CampusModel.Notice.SAVED, notice())
        assertEquals(queued, written())
    }

    @Test
    fun `a date of year 0000 is refused before anything is queued`() {
        model.saveTerm(null, TERM.copy(startsOn = "0000-03-02"))
        assertEquals(CampusModel.Notice.REFUSED, notice())
        model.saveCourse(null, COURSE.copy(slots = listOf(COURSE.slots.single().copy(from = "0000-03-02"))))
        assertEquals(CampusModel.Notice.REFUSED, notice())

        assertEquals(Campus.Timetable(emptyList(), emptyList()), shown())
    }

    /** Room takes no query on the main thread, where this scope runs the write: a fault of the app, not of the storage. */
    @Test
    fun `a save that ends in a fault of the app does not send the user to the storage`() {
        ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).build()).use { strict ->
            val live = CampusModel(Campus(UserData(strict.db)), settings, {}, strict.scope())

            live.saveCourse(null, COURSE)

            assertEquals(CampusModel.Notice.BROKEN, live.forms.value.shown?.notice)
        }
    }

    /** As while the rows are read again after a changed epoch (D24): no value typed is wrong, and the storage is not full. */
    @Test
    fun `a save of a course this device does not hold now says that it was not stored`() {
        val id = campus.addCourse("자료구조", DS)
        val draft = CourseDraft.of(shown().courses.single()).copy(room = "공학관 302")
        db.clearAllTables()

        model.saveCourse(id, draft)

        assertEquals(CampusModel.Notice.BROKEN, notice())
    }

    /** Each text is short enough, and what the edit goes over and what it sets are in one row of the Outbox. */
    @Test
    fun `an edit too long for the Outbox is not stored, and what was typed stays on the form`() {
        fun long(letter: String) = COURSE.copy(title = letter.repeat(300_000), instructor = letter.repeat(300_000), room = letter.repeat(300_000))
        model.saveCourse(null, long("\""))
        val course = shown().courses.single()
        val typed = CampusModel.Editing.Course(course.id, long("\\").copy(original = course))
        val rows = db.everything()

        model.edit(typed)
        model.save()

        assertEquals(rows, db.everything())
        assertEquals(typed, model.forms.value.shown?.typed)
        assertEquals(CampusModel.Notice.BROKEN, notice())
    }

    @Test
    fun `the draft being edited is kept by the model, not by the screen`() {
        val editing = CampusModel.Editing.Course(null, COURSE)

        model.edit(editing)
        assertEquals(editing, model.forms.value.shown?.typed)

        model.close()
        assertNull(model.forms.value.shown)
    }

    @Test
    fun `back keeps what was typed and refused, and not what was said of it`() {
        val editing = CampusModel.Editing.Course(null, COURSE.copy(title = " "))
        model.edit(CampusModel.Editing.Course(null, COURSE))
        model.type(editing)
        model.save()
        assertNotNull(notice())

        model.close()

        assertEquals(listOf(editing to null), model.forms.value.all.values.map { it.typed to it.notice })
    }

    /** The second press comes before the screen has shown the first, and the typing before it has locked the fields. */
    @Test
    fun `a save pressed twice before the store answers makes one course, as typed at the first press`() {
        val busy = Held()
        val scope = CoroutineScope(SupervisorJob() + busy)
        try {
            val live = CampusModel(campus, settings, {}, scope)
            live.edit(CampusModel.Editing.Course(null, COURSE))

            live.save()
            live.type(CampusModel.Editing.Course(null, COURSE.copy(title = "알고리즘")))
            live.save()
            busy.runAll()

            assertEquals(listOf(COURSE.title), shown().courses.map { it.title })
            assertNull(live.forms.value.shown)
        } finally {
            scope.cancel()
        }
    }

    /** The field that has the focus loses it as the fields go off, and what is typed next goes nowhere. */
    @Test
    fun `what does not read is refused at once, and the fields take typing on`() {
        val busy = Held()
        val scope = CoroutineScope(SupervisorJob() + busy)
        try {
            val live = CampusModel(campus, settings, {}, scope)
            live.edit(CampusModel.Editing.Term(null, TERM.copy(year = "20x")))

            live.save()

            val refused = requireNotNull(live.forms.value.shown)
            assertEquals(CampusModel.Notice.BAD_YEAR to false, refused.notice to refused.storing)
            live.type(CampusModel.Editing.Term(null, TERM))
            live.save()
            busy.runAll()
            assertEquals(listOf(TERM.title), shown().terms.map { it.title })
        } finally {
            scope.cancel()
        }
    }

    /** Whichever thread is first, the one pressed first is stored first (#239 decision 2). */
    @Test
    fun `two editors saved one after the other are stored in that order, whichever thread runs first`() {
        val busy = Held()
        val scope = CoroutineScope(SupervisorJob() + busy)
        try {
            val live = CampusModel(campus, settings, {}, scope)
            busy.runAll()
            live.edit(CampusModel.Editing.Term(null, TERM))
            live.save()
            live.edit(CampusModel.Editing.Course(null, COURSE))
            live.save()
            while (busy.runLast()) Unit

            val created = db.applied().map { (it as CreateItem).data.title }
            assertEquals(listOf(TERM.title, COURSE.title), created)
        } finally {
            scope.cancel()
        }
    }

    /** What the last save said: the editor why it was not stored, or the lists that it was. */
    private fun notice(): CampusModel.Notice? = model.forms.value.let { it.shown?.notice ?: it.done }

    private fun CampusModel.saveTerm(id: String?, draft: TermDraft) = save(CampusModel.Editing.Term(id, draft))

    private fun CampusModel.saveCourse(id: String?, draft: CourseDraft) = save(CampusModel.Editing.Course(id, draft))

    /** Saves [typed] in an editor of its own. */
    private fun CampusModel.save(typed: CampusModel.Editing) {
        close()
        edit(typed)
        save()
    }

    private fun written(): Int = db.applied().size

    private fun shown(): Campus.Timetable = runBlocking { campus.observe().first() }

    private companion object {
        val TERM = TermDraft("2026년 1학기", "2026", Semester.FIRST, "2026-03-02", "2026-06-19")
        val SPRING = TermFields(
            2026,
            Semester.FIRST,
            LocalDay(LocalDate.of(2026, 3, 2), "Asia/Seoul"),
            LocalDay(LocalDate.of(2026, 6, 19), "Asia/Seoul"),
        )
        val COURSE = CourseDraft(
            title = "자료구조",
            instructor = "김교수",
            room = "",
            credits = "3",
            slots = listOf(SlotDraft(setOf(1, 3), "09:00", "10:15", "2026-03-02", "2026-06-19")),
        )
        val DS = CourseFields(
            instructor = "김교수",
            credits = BigDecimal("3"),
            scheduleSlots = listOf(
                LocalTimeRule(listOf(1, 3), LocalTime.of(9, 0), LocalTime.of(10, 15), "Asia/Seoul", LocalDate.of(2026, 3, 2), LocalDate.of(2026, 6, 19)),
            ),
        )
    }
}
