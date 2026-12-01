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
import campuslife.wire.CourseFields
import campuslife.wire.LocalDay
import campuslife.wire.LocalTimeRule
import campuslife.wire.Semester
import campuslife.wire.TermFields
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CampusModelTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: CampusLifeDatabase
    private lateinit var campus: Campus
    private lateinit var settings: AlarmSettings
    private lateinit var model: CampusModel
    private var replans = 0

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        campus = Campus(UserData(db))
        settings = AlarmSettings(context.getSharedPreferences("campus-model-test", Context.MODE_PRIVATE))
        model = CampusModel(campus, settings, { replans++ }, CoroutineScope(Dispatchers.Unconfined))
    }

    @After
    fun close() = db.close()

    @Test
    fun `a course typed with its slots is saved as typed fields, blank text left out`() {
        model.saveCourse(null, COURSE)

        val saved = shown().courses.single()
        assertEquals("자료구조" to DS, saved.title to saved.fields)
        assertEquals(CampusModel.Notice.SAVED, model.notice.value)
        assertEquals(COURSE, CourseDraft.of(saved))
    }

    @Test
    fun `a term typed is saved in the display zone, and saving it again edits the same term`() {
        model.saveTerm(null, TERM)
        val id = shown().terms.single().id
        assertEquals(SPRING, shown().terms.single().fields)

        model.saveTerm(id, TERM.copy(endsOn = "2026-06-26"))

        val edited = shown().terms.single()
        assertEquals(id to LocalDate.of(2026, 6, 26), edited.id to edited.fields.endsOn.date)
        assertEquals(TERM.copy(endsOn = "2026-06-26"), TermDraft.of(edited))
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
            { model.saveCourse(null, COURSE.copy(credits = "셋")) } to CampusModel.Notice.BAD_CREDITS,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(start = "9:00")))) } to CampusModel.Notice.BAD_TIME,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(end = "24:00")))) } to CampusModel.Notice.BAD_TIME,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(until = "6/19")))) } to CampusModel.Notice.BAD_DATE,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(weekdays = emptySet())))) } to CampusModel.Notice.NO_WEEKDAY,
            { model.saveCourse(null, COURSE.copy(slots = listOf(slot.copy(end = "08:00")))) } to CampusModel.Notice.REFUSED,
        )

        for ((save, notice) in cases) {
            save()
            assertEquals(notice, model.notice.value)
        }
        assertEquals(Campus.Timetable(emptyList(), emptyList()), runBlocking { campus.observe().first() })
    }

    @Test
    fun `removing takes it off what is shown`() {
        model.saveCourse(null, COURSE)

        model.remove(shown().courses.single().id)

        assertEquals(CampusModel.Notice.REMOVED, model.notice.value)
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
