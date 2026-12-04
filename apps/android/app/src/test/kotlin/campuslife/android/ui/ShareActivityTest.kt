package campuslife.android.ui

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.android.data.CaptureOutbox
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
        val own = Uri.fromFile(app.filesDir.resolve("blobs").apply { mkdirs() }.resolve("x"))

        share(Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, own))

        assertEquals(emptyList<CaptureOutbox.CaptureView>(), captures())
    }

    private fun provided(uri: String, content: String): Uri =
        Uri.parse(uri).also { shadowOf(app.contentResolver).registerInputStreamSupplier(it) { content.byteInputStream() } }

    /** Starts the share screen with [intent] and waits until it finished. */
    private fun share(intent: Intent) {
        val activity = Robolectric.buildActivity(ShareActivity::class.java, intent.setClass(app, ShareActivity::class.java)).setup().get()
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!activity.isFinishing) {
            assertTrue("timed out", System.nanoTime() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun captures(): List<CaptureOutbox.CaptureView> = runBlocking { app.graph.captures.observe().first() }
}
