package campuslife.android.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.android.R
import campuslife.android.data.BlobEvent
import campuslife.android.data.CaptureOutbox
import campuslife.wire.CommitCapture
import campuslife.wire.MutationSerializer
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.wireJson
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowToast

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
    fun `a shared URL is a capture with no file, from the app that shared it`() {
        share(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.invalid/notice")
                .putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://com.example.notes")),
        )

        assertEquals(listOf(true to 0), captures().map { it.sealed to it.attachments })
        assertEquals(listOf(Origin(OriginType.SHARE, app = "com.example.notes")), commits().map { it.capture.origin })
    }

    @Test
    fun `a referrer that names no app leaves the app out, as the contract has no empty one`() {
        share(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.invalid/notice")
                .putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://")),
        )

        assertEquals(listOf(Origin(OriginType.SHARE)), commits().map { it.capture.origin })
    }

    @Test
    fun `a screen turned while it copies still finishes once the copy is done`() {
        val gate = CountDownLatch(1)
        val uri = Uri.parse("content://campuslife.test/slow")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            gate.await()
            "abc".byteInputStream()
        }
        val controller = Robolectric.buildActivity(ShareActivity::class.java, shareOf(uri)).setup()

        controller.recreate()
        gate.countDown()
        finished(controller)

        assertEquals(listOf(true to 1), captures().map { it.sealed to it.attachments })
        // Robolectric names a referrer of its own for every screen; only the origin's type is this test's.
        assertEquals(listOf(OriginType.SHARE), commits().map { it.capture.origin.type })
    }

    @Test
    fun `a share whose process died while it copied is copied again as the screen comes back`() {
        val opened = AtomicInteger()
        val gate = CountDownLatch(1)
        val uri = Uri.parse("content://campuslife.test/restored")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            if (opened.incrementAndGet() == 1) {
                // The copy of the process that died: it never ends.
                gate.await()
                throw IOException("the process died")
            }
            "abc".byteInputStream()
        }
        val dead = Robolectric.buildActivity(ShareActivity::class.java, shareOf(uri)).setup()
        try {
            waitUntil { opened.get() == 1 }
            val saved = Bundle().also { dead.saveInstanceState(it) }

            finished(Robolectric.buildActivity(ShareActivity::class.java, shareOf(uri)).setup(saved))
        } finally {
            gate.countDown()
        }
        finished(dead)

        assertEquals(listOf(true to 1), captures().map { it.sealed to it.attachments })
    }

    @Test
    fun `a file URI, which would read this app's own files, is not taken`() {
        // The file is there and the resolver would hand its bytes: only the scheme keeps it out.
        val file = app.filesDir.resolve("blobs").apply { mkdirs() }.resolve("x").apply { writeText("abc") }
        val own = Uri.fromFile(file).also { shadowOf(app.contentResolver).registerInputStreamSupplier(it) { file.inputStream() } }

        share(Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, own))

        assertEquals(emptyList<CaptureOutbox.CaptureView>(), captures())
    }

    @Test
    fun `a share the user left while it copied is still kept, and the user told`() {
        val gate = CountDownLatch(1)
        val uri = Uri.parse("content://campuslife.test/left")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            gate.await()
            "abc".byteInputStream()
        }
        val controller = Robolectric.buildActivity(ShareActivity::class.java, shareOf(uri)).setup()

        // Back while it copies: the screen goes, the copy does not.
        controller.get().finish()
        controller.pause().stop().destroy()
        gate.countDown()

        waitUntil { ShadowToast.getLatestToast() != null }
        assertEquals(app.getString(R.string.share_kept), ShadowToast.getTextOfLatestToast())
        assertEquals(listOf(true to 1), captures().map { it.sealed to it.attachments })
    }

    @Test
    fun `a screen restored after its copy ended does not copy again`() {
        val opened = AtomicInteger()
        val uri = Uri.parse("content://campuslife.test/done")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            opened.incrementAndGet()
            "abc".byteInputStream()
        }
        val first = Robolectric.buildActivity(ShareActivity::class.java, shareOf(uri)).setup()
        waitUntil { first.get().isFinishing }
        val saved = Bundle().also { first.saveInstanceState(it) }
        first.pause().stop().destroy()

        finished(Robolectric.buildActivity(ShareActivity::class.java, shareOf(uri)).setup(saved))

        assertEquals(1, opened.get())
        assertEquals(listOf(true to 1), captures().map { it.sealed to it.attachments })
    }

    private fun provided(uri: String, content: String): Uri =
        Uri.parse(uri).also { shadowOf(app.contentResolver).registerInputStreamSupplier(it) { content.byteInputStream() } }

    /** Starts the share screen with [intent], waits until it finished, and destroys it, as the system would. */
    private fun share(intent: Intent) {
        finished(Robolectric.buildActivity(ShareActivity::class.java, intent.setClass(app, ShareActivity::class.java)).setup())
    }

    private fun shareOf(uri: Uri): Intent =
        Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri).setClass(app, ShareActivity::class.java)

    /** Waits until the screen [controller] holds now finished, and destroys it, as the system would. */
    private fun finished(controller: ActivityController<ShareActivity>) {
        waitUntil { controller.get().isFinishing }
        controller.pause().stop().destroy()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /** The capture.commits a pass would send once every Blob is stored, read off the main thread. */
    private fun commits(): List<CommitCapture> = offMain {
        val store = app.graph.store
        for (upload in store.uploads()) store.onUpload(upload.sha256, BlobEvent.HUB_HAS_BLOB)
        store.nextBatch().map { wireJson.decodeFromString(MutationSerializer, it.body) }.filterIsInstance<CommitCapture>()
    }

    /** Read once, with no observer left behind on the app's store for a later test to trip on. */
    private fun captures(): List<CaptureOutbox.CaptureView> = offMain { app.graph.captures.views() }

    /** The app's store refuses the main thread, as the app's own reads run off it. */
    private fun <T> offMain(block: () -> T): T {
        var result: Result<T>? = null
        thread { result = runCatching(block) }.join()
        return result!!.getOrThrow()
    }
}
