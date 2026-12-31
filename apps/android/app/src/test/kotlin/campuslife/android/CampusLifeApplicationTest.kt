package campuslife.android

import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import campuslife.android.data.Captures
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Duration
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What a new process of the app does before any screen opens. */
@RunWith(AndroidJUnit4::class)
class CampusLifeApplicationTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a new process seals a recording whose process died, and looks over the originals, though no screen opens`() {
        awaitUpkeep()
        val id = offMain { app.graph.captures.open(Origin(OriginType.RECORD)) }
        File(app.filesDir, "${AppGraph.RECORDINGS}/$id").apply { mkdirs() }.resolve("seg-00000.m4a").writeText("abc")
        val abandoned = File(File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }, "incoming-123.part").apply { writeText("사") }

        // The process starts again, woken by WorkManager, an alarm or the boot, not by the user.
        app.onCreate()

        waitFor { offMain { app.graph.captures.sealOf(id) } == Captures.Seal.SEALED }
        // Sealed with its segment, not dropped as a recording that left nothing.
        assertEquals(1, offMain { app.graph.db.cache().rowsOf("attachment") }.size)
        waitFor { !abandoned.exists() }
        waitFor { WorkManager.getInstance(app).getWorkInfosForUniqueWork("upkeep").get().size == 1 }
    }

    @Test
    fun `a new process takes in a photo that a process before took and did not store`() {
        awaitUpkeep()
        val taken = File(app.filesDir, "${AppGraph.PHOTOS}/1772413200000-11111111-1111-4111-8111-111111111111/photo.jpg")
        taken.apply { parentFile!!.mkdirs() }.writeText("칠판")

        app.onCreate()

        waitFor { !taken.exists() }
        assertEquals("11111111-1111-4111-8111-111111111111", offMain { app.graph.db.cache().rowsOf("capture") }.single().id)
        assertEquals(1, offMain { app.graph.db.cache().rowsOf("attachment") }.size)
    }

    /** The phone alone holds the data (D50): there is nothing to connect to, and the app does not ask for it. */
    @Test
    fun `the app asks for no internet`() {
        val asked = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()

        assertFalse(asked.joinToString(), "android.permission.INTERNET" in asked)
    }

    private fun <T> offMain(block: () -> T): T {
        var result: Result<T>? = null
        thread { result = runCatching(block) }.join()
        return result!!.getOrThrow()
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < until)
            Thread.sleep(20)
        }
    }
}
