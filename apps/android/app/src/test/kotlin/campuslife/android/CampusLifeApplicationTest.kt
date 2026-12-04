package campuslife.android

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Duration
import kotlin.concurrent.thread
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What a new process of the app does before any screen opens. */
@RunWith(AndroidJUnit4::class)
class CampusLifeApplicationTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a new process seals a recording whose process died, though no screen opens`() {
        var id = ""
        thread { id = app.graph.captures.open(Origin(OriginType.RECORD)) }.join()
        File(app.filesDir, "${AppGraph.RECORDINGS}/$id").apply { mkdirs() }.resolve("seg-00000.m4a").writeText("abc")

        // The process starts again, woken by WorkManager, an alarm or the boot, not by the user.
        app.onCreate()

        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (isOpen(id)) {
            assertTrue("timed out", System.nanoTime() < until)
            Thread.sleep(20)
        }
    }

    private fun isOpen(id: String): Boolean {
        var open = true
        thread { open = app.graph.captures.isOpen(id) }.join()
        return open
    }
}
