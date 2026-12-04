package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.campus.Campus
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.UserData
import campuslife.android.record.RecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.wire.CourseFields
import java.io.File
import java.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val sent = mutableListOf<String>()
    private lateinit var db: CampusLifeDatabase
    private lateinit var campus: Campus
    private lateinit var model: RecordModel

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        campus = Campus(UserData(db))
        val captures = CaptureOutbox(db, BlobFiles(folder.newFolder("blobs")), Clock.systemUTC())
        val recordings = Recordings(folder.newFolder("recordings"), campus, captures, { NoRecorder }, StillClock)
        val commands = object : RecordCommands {
            override fun start(courseId: String) {
                sent += "start $courseId"
            }

            override fun pause() {
                sent += "pause"
            }

            override fun resume() {
                sent += "resume"
            }

            override fun stop() {
                sent += "stop"
            }
        }
        model = RecordModel(recordings, commands, campus, scope)
    }

    /** Stopped before the store closes, so no collector of it runs a query on a closed store into a later test. */
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @After
    fun close() {
        scope.cancel()
        db.close()
    }

    @Test
    fun `a recording starts of the course chosen, and none starts before one is`() {
        model.start()
        assertEquals(emptyList<String>(), sent)

        val course = campus.addCourse("자료구조", CourseFields())
        model.choose(course)
        model.start()
        model.pause()
        model.resume()
        model.stop()

        assertEquals(course, model.course.value)
        assertEquals(listOf("start $course", "pause", "resume", "stop"), sent)
    }

    @Test
    fun `the courses to choose from are those shown, and nothing is recording at first`() {
        campus.addCourse("자료구조", CourseFields())

        val shown = runBlocking { withTimeout(5_000) { model.timetable.first { it.courses.isNotEmpty() } } }

        assertEquals(listOf("자료구조"), shown.courses.map { it.title })
        assertEquals(Recordings.State.Idle, model.state.value)
        assertEquals(emptyList<Recordings.Recovered>(), model.recovered.value)
    }

    private object NoRecorder : SegmentRecorder {
        override fun start(first: File, next: () -> File, listener: SegmentRecorder.Listener) = error("not in this test")

        override fun pause() = Unit

        override fun resume() = Unit

        override fun stop() = Unit
    }

    private object StillClock : RecordingClock {
        override fun monoNs(): Long = 1

        override fun wallMs(): Long = 1

        override fun bootId(): String = "1"
    }
}
