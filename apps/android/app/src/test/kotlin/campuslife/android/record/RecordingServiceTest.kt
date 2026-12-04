package campuslife.android.record

import android.Manifest
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.CampusLifeApplication
import campuslife.android.campus.Campus
import campuslife.wire.CourseFields
import campuslife.wire.Timeline
import campuslife.wire.TimelineEventType
import campuslife.wire.wireJson
import java.io.File
import java.time.Duration
import kotlin.concurrent.thread
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

@RunWith(AndroidJUnit4::class)
class RecordingServiceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a recording runs in a microphone foreground service of this app alone`() {
        val info = context.packageManager.getServiceInfo(ComponentName(context, RecordingService::class.java), 0)

        assertFalse(info.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, info.foregroundServiceType)
        val asked = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        assertTrue(
            asked.containsAll(
                setOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.FOREGROUND_SERVICE, Manifest.permission.FOREGROUND_SERVICE_MICROPHONE),
            ),
        )
    }

    @Test
    fun `the system does not start a recording service again after it killed the process`() {
        val service = Robolectric.buildService(RecordingService::class.java).create().get()

        val restart = service.onStartCommand(Intent(context, RecordingService::class.java).setAction(RecordingService.ACTION_STOP), 0, 1)

        assertEquals(Service.START_NOT_STICKY, restart)
    }

    @Test
    fun `a recording starts its service in the foreground with a notification, as a microphone service`() {
        val service = startRecording()

        assertNotNull(shadowOf(service.get()).lastForegroundNotification)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, service.get().foregroundServiceType)
        stopRecording(service)
    }

    @Test
    fun `a recording started during a call is interrupted from its start`() {
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL

        val service = startRecording()

        val id = (app.graph.recordings.state.value as Recordings.State.Recording).captureId
        val journal = File(app.filesDir, "${AppGraph.RECORDINGS}/$id/recording.json").readText()
        val timeline = wireJson.decodeFromJsonElement(Timeline.serializer(), wireJson.parseToJsonElement(journal).jsonObject.getValue("timeline"))
        assertEquals(listOf(TimelineEventType.START, TimelineEventType.INTERRUPTED), timeline.events.take(2).map { it.type })
        stopRecording(service)
    }

    /** Starts recording a new course through the service, as the screen does, and waits for it to be recording. */
    private fun startRecording(): ServiceController<RecordingService> {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        var course = ""
        thread { course = Campus(app.graph.items).addCourse("자료구조", CourseFields()) }.join()
        val start = Intent(app, RecordingService::class.java).setAction(RecordingService.ACTION_START).putExtra(RecordingService.EXTRA_COURSE_ID, course)
        val service = Robolectric.buildService(RecordingService::class.java, start).create().startCommand(0, 1)
        waitFor { app.graph.recordings.state.value is Recordings.State.Recording }
        return service
    }

    /** Stops the recording and ends the service, so nothing it started outlives the test. */
    private fun stopRecording(service: ServiceController<RecordingService>) {
        service.get().onStartCommand(Intent(app, RecordingService::class.java).setAction(RecordingService.ACTION_STOP), 0, 2)
        waitFor { app.graph.recordings.state.value == Recordings.State.Idle }
        shadowOf(Looper.getMainLooper()).idle()
        service.destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < until)
            Thread.sleep(20)
        }
    }
}
