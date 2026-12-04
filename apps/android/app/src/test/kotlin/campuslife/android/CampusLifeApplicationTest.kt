package campuslife.android

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CaptureOutbox
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Duration
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What a new process of the app does before any screen opens. */
@RunWith(AndroidJUnit4::class)
class CampusLifeApplicationTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a new process seals a recording whose process died, though no screen opens`() {
        // The recovery of the process this test runs in is done before the dead recording is made.
        Thread.getAllStackTraces().keys.filter { it.name == "recording-recovery" }.forEach { it.join(10_000) }
        var id = ""
        thread { id = app.graph.captures.open(Origin(OriginType.RECORD)) }.join()
        File(app.filesDir, "${AppGraph.RECORDINGS}/$id").apply { mkdirs() }.resolve("seg-00000.m4a").writeText("abc")

        // The process starts again, woken by WorkManager, an alarm or the boot, not by the user.
        app.onCreate()

        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (view(id)?.sealed != true) {
            assertTrue("timed out", System.nanoTime() < until)
            Thread.sleep(20)
        }
        // Sealed with its segment, so its capture.commit is queued; not dropped as a recording that left nothing.
        assertEquals(1, view(id)?.attachments)
    }

    private fun view(id: String): CaptureOutbox.CaptureView? {
        var found: CaptureOutbox.CaptureView? = null
        thread { found = runBlocking { app.graph.captures.observe().first() }.firstOrNull { it.id == id } }.join()
        return found
    }
}
