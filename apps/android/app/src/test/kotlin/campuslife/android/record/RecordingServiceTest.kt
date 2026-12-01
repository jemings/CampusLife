package campuslife.android.record

import android.Manifest
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric

@RunWith(AndroidJUnit4::class)
class RecordingServiceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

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
}
