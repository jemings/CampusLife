package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.campus.Campus
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.UserData
import campuslife.wire.CourseFields
import campuslife.wire.LocalTimeRule
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Home as time goes, with no change to what is stored (#15 decision 5). */
@RunWith(AndroidJUnit4::class)
class HomeModelTest {
    private lateinit var store: ModelStore
    private lateinit var data: UserData

    @Before
    fun open() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        data = UserData(store.db)
        // Wednesdays 09:00 to 10:15.
        val slot = LocalTimeRule(listOf(3), LocalTime.of(9, 0), LocalTime.of(10, 15), "Asia/Seoul", LocalDate.of(2026, 3, 2), LocalDate.of(2026, 6, 19))
        Campus(data).addCourse("자료구조", CourseFields(scheduleSlots = listOf(slot)))
    }

    @After
    fun close() = store.close()

    @Test
    fun `the class turns from next to on to the one after as its times come, and today at midnight`() {
        val time = TestCoroutineScheduler()
        // 08:59 on Wednesday 2026-03-04 in Seoul.
        val clock = TestClock { Instant.parse("2026-03-03T23:59:00Z").plusMillis(time.currentTime) }
        val scope = store.scope(UnconfinedTestDispatcher(time))
        val agenda = AgendaModel(data, clock, scope)
        // Read before the time is turned, so that what turns it is this thread alone.
        val timetable = runBlocking { withTimeout(TIMEOUT) { agenda.list.filterNotNull().first().let { Campus(data).observe().first() } } }
        val model = HomeModel(flowOf(timetable), agenda, clock, scope)
        scope.launch { model.board.collect {} }
        val first = model.board.value!!
        assertEquals(false to Instant.parse("2026-03-04T00:00:00Z"), first.on to first.next?.start)

        fun after(minutes: Long): HomeBoard {
            time.advanceTimeBy(minutes * 60_000)
            time.runCurrent()
            return model.board.value!!
        }

        assertEquals(true, after(1).on)
        after(75).let { assertEquals(false to Instant.parse("2026-03-11T00:00:00Z"), it.on to it.next?.start) }
        assertEquals(1, model.board.value!!.today.size)
        assertEquals(0, after(14 * 60).today.size)
    }

    /** A phone asleep runs its timers late, and the user may set its clock. */
    @Test
    fun `looked at again, home reads the time from the clock, though no timer ran`() {
        var now = Instant.parse("2026-03-03T23:59:00Z")
        val clock = TestClock { now }
        val model = HomeModel(Campus(data).observe(), AgendaModel(data, clock, store.scope()), clock, store.scope())
        store.scope().launch { model.board.collect {} }
        assertEquals(false, shown(model) { it.hasCourses }.on)

        now = Instant.parse("2026-03-04T00:30:00Z")
        model.lookAgain()

        assertEquals(now, shown(model) { it.on }.now)
    }

    @Test
    fun `home says nothing before the courses are read`() {
        val clock = TestClock { Instant.parse("2026-03-04T00:00:00Z") }
        val timetable = MutableSharedFlow<Campus.Timetable>(replay = 1)
        val agenda = AgendaModel(data, clock, store.scope())
        val model = HomeModel(timetable, agenda, clock, store.scope())
        store.scope().launch { model.board.collect {} }
        runBlocking { withTimeout(TIMEOUT) { agenda.list.filterNotNull().first() } }
        assertNull(model.board.value)

        timetable.tryEmit(Campus.Timetable(emptyList(), emptyList()))

        assertEquals(false, shown(model) { true }.hasCourses)
    }

    private fun shown(model: HomeModel, until: (HomeBoard) -> Boolean): HomeBoard =
        runBlocking { withTimeout(TIMEOUT) { model.board.filterNotNull().first(until) } }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
