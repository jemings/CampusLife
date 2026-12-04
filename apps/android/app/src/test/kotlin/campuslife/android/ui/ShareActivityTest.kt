package campuslife.android.ui

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.android.data.CaptureOutbox
import java.time.Duration
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/** Decision 14: what another app shares is copied into a Capture before the share screen goes. */
@RunWith(AndroidJUnit4::class)
class ShareActivityTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun `a shared file is copied into a sealed capture before the screen finishes`() {
        val uri = provided("content://campuslife.test/notes/1", "abc")

        share(Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri))

        assertEquals(listOf(true to 1), captures().map { it.sealed to it.attachments })
    }

    @Test
    fun `files shared together are one capture`() {
        val uris = arrayListOf(provided("content://campuslife.test/notes/1", "abc"), provided("content://campuslife.test/notes/2", "de"))

        share(Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris))

        assertEquals(listOf(true to 2), captures().map { it.sealed to it.attachments })
    }

    @Test
    fun `a shared URL is a capture with no file`() {
        share(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.invalid/notice"))

        assertEquals(listOf(true to 0), captures().map { it.sealed to it.attachments })
    }

    @Test
    fun `a file URI, which would read this app's own files, is not taken`() {
        // The file is there and the resolver would hand its bytes: only the scheme keeps it out.
        val file = app.filesDir.resolve("blobs").apply { mkdirs() }.resolve("x").apply { writeText("abc") }
        val own = Uri.fromFile(file).also { shadowOf(app.contentResolver).registerInputStreamSupplier(it) { file.inputStream() } }

        share(Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, own))

        assertEquals(emptyList<CaptureOutbox.CaptureView>(), captures())
    }

    private fun provided(uri: String, content: String): Uri =
        Uri.parse(uri).also { shadowOf(app.contentResolver).registerInputStreamSupplier(it) { content.byteInputStream() } }

    /** Starts the share screen with [intent], waits until it finished, and destroys it, as the system would. */
    private fun share(intent: Intent) {
        val controller = Robolectric.buildActivity(ShareActivity::class.java, intent.setClass(app, ShareActivity::class.java)).setup()
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!controller.get().isFinishing) {
            assertTrue("timed out", System.nanoTime() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        controller.pause().stop().destroy()
    }

    /** Read once, with no observer left behind on the app's store for a later test to trip on. */
    private fun captures(): List<CaptureOutbox.CaptureView> {
        var views: Result<List<CaptureOutbox.CaptureView>>? = null
        // The app's store refuses the main thread, as the app's own reads run off it.
        thread { views = runCatching { app.graph.captures.views() } }.join()
        return views!!.getOrThrow()
    }
}
