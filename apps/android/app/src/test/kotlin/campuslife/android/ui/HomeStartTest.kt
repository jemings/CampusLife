package campuslife.android.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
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
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** Home over its models, with the system's dialogs stood in for (#15 decisions 5 and 18). */
@RunWith(AndroidJUnit4::class)
class HomeStartTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val restoration by lazy { StateRestorationTester(compose) }
    private val system = Dialogs()
    private val asked = mutableListOf<String>()
    private val screen = Screen()

    /** Wednesday 2026-03-04 08:59 in Seoul. */
    @Volatile
    private var now = Instant.parse("2026-03-03T23:59:00Z")
    private lateinit var store: ModelStore
    private lateinit var course: String

    @Before
    fun open() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        val data = UserData(store.db)
        val campus = Campus(data)
        course = campus.addCourse("자료구조", CourseFields(scheduleSlots = listOf(HomeFixtures.slot(listOf(3), "09:00", "10:15"))))
        val clock = TestClock { now }
        val captures = CaptureOutbox(store.db, BlobFiles(folder.newFolder("blobs")), clock)
        val recordings = Recordings(folder.newFolder("recordings"), campus, captures, { NoRecorder }, StillClock)
        val record = RecordModel(recordings, Commands(), campus, store.scope())
        val home = HomeModel(campus.observe(), AgendaModel(data, clock, store.scope()), clock, store.scope())
        val note = QuickNoteModel({}, store.scope())
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = system
        }
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner, LocalLifecycleOwner provides screen) {
                HomeScreen(
                    AppLayout(NavigationSuiteType.ShortNavigationBarCompact),
                    home,
                    record,
                    note,
                    linked = true,
                    toSend = 0,
                    attention = 0,
                    awaiting = 0,
                    onPhoto = {},
                    onImport = { asked += "import $it" },
                    onOpenItem = {},
                    onGo = {},
                )
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(HOME_RECORD)).fetchSemanticsNodes().isNotEmpty() }
    }

    @After
    fun close() = store.close()

    @Test
    fun `with the microphone allowed a tap starts the class's course at once`() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.RECORD_AUDIO)

        tapStart()

        assertEquals(listOf("start $course"), asked)
        assertEquals(0, system.launched.size)
    }

    @Test
    fun `without it a tap asks for it, once however often tapped, and the answer yes starts the recording once`() {
        tapStart()
        tapStart()
        assertEquals(1, system.launched.size)
        assertEquals(emptyList<String>(), asked)

        compose.runOnIdle { system.allow(true) }

        compose.runOnIdle { assertEquals(listOf("start $course"), asked) }
    }

    @Test
    fun `the answer that comes after the window folded starts the course tapped before`() {
        tapStart()

        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { system.allow(true) }

        compose.runOnIdle { assertEquals(listOf("start $course"), asked) }
        assertEquals(1, system.launched.size)
    }

    @Test
    fun `tapped again after the window folded under the dialog, it is still asked once`() {
        tapStart()

        restoration.emulateSavedInstanceStateRestore()
        tapStart()

        assertEquals(1, system.launched.size)
    }

    /** A phone asleep runs the timer late: the class began meanwhile. */
    @Test
    fun `home that comes back reads the time again`() {
        compose.onNodeWithText(context.getString(R.string.home_class_next)).assertExists()

        compose.runOnIdle { screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE) }
        now = Instant.parse("2026-03-04T00:30:00Z")
        compose.runOnIdle { screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) }

        val going = context.getString(R.string.home_class_now)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(going)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `the answer no starts nothing and says what is missing, and the next tap asks again`() {
        tapStart()

        compose.runOnIdle { system.allow(false) }

        compose.onNodeWithText(context.getString(R.string.record_microphone_needed)).assertExists()
        assertEquals(emptyList<String>(), asked)
        tapStart()
        assertEquals(2, system.launched.size)
    }

    @Test
    fun `files picked go on, and a picker closed with none asks for nothing`() {
        val file = Uri.parse("content://files.example.invalid/1")

        pickFiles()
        compose.runOnIdle { system.pick(emptyList()) }
        compose.runOnIdle { assertEquals(emptyList<String>(), asked) }

        pickFiles()
        compose.runOnIdle { system.pick(listOf(file)) }
        compose.runOnIdle { assertEquals(listOf("import [$file]"), asked) }
    }

    private fun tapStart() {
        compose.onNodeWithTag(HOME_RECORD).performClick()
        compose.waitForIdle()
    }

    private fun pickFiles() {
        val named = context.getString(R.string.capture_import)
        compose.onNodeWithTag(HOME_LIST).performScrollToNode(hasText(named))
        compose.onNodeWithText(named).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** The lifecycle of the screen home is on, as the test turns it. */
    private class Screen : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    /** The recording service, told but not run. */
    private inner class Commands : RecordCommands {
        override fun start(courseId: String) {
            asked += "start $courseId"
        }

        override fun pause() = Unit

        override fun resume() = Unit

        override fun stop() = Unit
    }

    /** The system's permission dialog and file picker, which wait to be answered. */
    private class Dialogs : ActivityResultRegistry() {
        val launched = mutableListOf<Int>()

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launched += requestCode
        }

        fun allow(microphone: Boolean) {
            val result = if (microphone) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            answer(
                Activity.RESULT_OK,
                Intent()
                    .putExtra(ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSIONS, arrayOf(Manifest.permission.RECORD_AUDIO))
                    .putExtra(ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS, intArrayOf(result)),
            )
        }

        fun pick(files: List<Uri>) = answer(if (files.isEmpty()) Activity.RESULT_CANCELED else Activity.RESULT_OK, Intent().setData(files.firstOrNull()))

        private fun answer(result: Int, data: Intent) {
            dispatchResult(launched.last(), result, data)
        }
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
