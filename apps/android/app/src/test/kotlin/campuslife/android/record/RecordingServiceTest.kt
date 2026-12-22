package campuslife.android.record

import android.Manifest
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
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
import org.robolectric.util.ReflectionHelpers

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
        val service = Robolectric.buildService(RecordingService::class.java).create()

        val restart = service.get().onStartCommand(Intent(context, RecordingService::class.java).setAction(RecordingService.ACTION_STOP), 0, 1)

        assertEquals(Service.START_NOT_STICKY, restart)
        end(service)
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
        assertEquals(listOf(TimelineEventType.START, TimelineEventType.INTERRUPTED), journalEvents(id).take(2))
        stopRecording(service)
    }

    @Test
    fun `a recording the system silences as it starts is silenced from then on`() {
        val service = startRecording { started ->
            val audio = shadowOf(started.getSystemService(AudioManager::class.java))
            val config = audio.createActiveRecordingConfiguration(1, MediaRecorder.AudioSource.MIC, app.packageName)
            ReflectionHelpers.setField(config, "mClientSilenced", true)
            audio.setActiveRecordingConfigurations(listOf(config), false)
        }

        val id = (app.graph.recordings.state.value as Recordings.State.Recording).captureId
        waitFor { TimelineEventType.SILENCED in journalEvents(id) }
        stopRecording(service)
    }

    /** The system's file picker may stand over the app's activity: it is that one the notification comes to, not one more over both. */
    @Test
    fun `the recording's notification comes to the activity there is, whatever stands over it`() {
        val service = startRecording()

        val opens = shadowOf(shadowOf(service.get()).lastForegroundNotification.contentIntent).savedIntent

        assertEquals(MainActivity.ACTION_SHOW_RECORDING, opens.action)
        assertTrue(opens.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(opens.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        stopRecording(service)
    }

    private fun journalEvents(id: String): List<TimelineEventType> {
        val journal = File(app.filesDir, "${AppGraph.RECORDINGS}/$id/recording.json").readText()
        val timeline = wireJson.decodeFromJsonElement(Timeline.serializer(), wireJson.parseToJsonElement(journal).jsonObject.getValue("timeline"))
        return timeline.events.map { it.type }
    }

    /** Starts recording a new course through the service, as the screen does, and waits for it to be recording. */
    private fun startRecording(before: (RecordingService) -> Unit = {}): ServiceController<RecordingService> {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        var course = ""
        thread { course = Campus(app.graph.items).addCourse("자료구조", CourseFields()) }.join()
        val start = Intent(app, RecordingService::class.java).setAction(RecordingService.ACTION_START).putExtra(RecordingService.EXTRA_COURSE_ID, course)
        val service = Robolectric.buildService(RecordingService::class.java, start).create()
        before(service.get())
        service.startCommand(0, 1)
        waitFor { app.graph.recordings.state.value is Recordings.State.Recording }
        return service
    }

    /** Stops the recording and ends the service, so nothing it started outlives the test. */
    private fun stopRecording(service: ServiceController<RecordingService>) {
        service.get().onStartCommand(Intent(app, RecordingService::class.java).setAction(RecordingService.ACTION_STOP), 0, 2)
        waitFor { app.graph.recordings.state.value == Recordings.State.Idle }
        end(service)
    }

    /** Waits for the service to finish what it was told on its thread, then destroys it. */
    private fun end(service: ServiceController<RecordingService>) {
        waitFor { shadowOf(service.get()).isStoppedBySelf }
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
