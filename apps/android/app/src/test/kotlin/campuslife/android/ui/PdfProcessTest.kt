package campuslife.android.ui

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** A PDF drawn in a process of its own ([PdfService]), with both ends of the call in the one process there is here. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PdfProcessTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val ends = mutableListOf<Int>()
    private var begun = 0

    /** A process that has [document], and dies as [dies] says of a call. */
    private inner class Drawing(document: () -> PdfDocument, private val dies: (code: Int) -> Boolean = { false }) {
        private val binder = PdfBinder({ document() }, end = {})
        var alive = true

        fun link(): RemotePdf.Link {
            val at = begun++
            val there = object : IBinder by binder {
                override fun isBinderAlive() = alive

                override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (!alive || dies(code)) {
                        alive = false
                        throw DeadObjectException()
                    }
                    return binder.transact(code, data, reply, flags)
                }
            }
            return RemotePdf.Link(there) { ends += at }
        }
    }

    private class Pages : PdfDocument {
        override val pageCount = 3

        override fun pageSize(index: Int) = PageSize(100 + index, 200)

        override fun render(index: Int, bitmap: Bitmap) {
            check(index != 2) { "page 2 cannot be drawn" }
            bitmap.setPixel(1, 0, Color.RED)
        }

        override fun close() = Unit
    }

    /** One descriptor made from another's Parcel does not work here, so nothing reads it. */
    private fun file(): ParcelFileDescriptor = ParcelFileDescriptor.open(folder.newFile(), ParcelFileDescriptor.MODE_READ_ONLY)

    @Test
    fun `a page is drawn there over what the bitmap holds`() {
        val pdf = RemotePdf(file(), Drawing({ Pages() })::link)
        val bitmap = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }

        pdf.render(1, bitmap)

        assertEquals(3 to PageSize(101, 200), pdf.pageCount to pdf.pageSize(1))
        assertEquals(listOf(Color.BLUE, Color.RED, Color.BLUE), (0..2).map { bitmap.getPixel(it, 0) })
        assertThrows("a page that cannot be drawn is no end of the document", IllegalStateException::class.java) { pdf.render(2, bitmap) }
        pdf.render(1, bitmap)
        pdf.close()
        assertEquals(listOf(0), ends)
    }

    @Test
    fun `a PDF that is locked or cannot be read is told apart, and its process is let go`() {
        assertThrows(SecurityException::class.java) { RemotePdf(file(), Drawing({ throw SecurityException("password") })::link) }
        assertThrows(IOException::class.java) { RemotePdf(file(), Drawing({ throw IOException("no PDF") })::link) }
        assertEquals(listOf(0, 1), ends)
    }

    /** However often it is asked: the file may be what ends the process, and would end each that is begun for it. */
    @Test
    fun `a PDF that ends the process it is read or drawn in is given up`() {
        assertThrows(RendererDied::class.java) { RemotePdf(file(), Drawing({ Pages() }, dies = { it == PdfBinder.OPEN })::link) }
        assertEquals(1, begun)

        val pdf = RemotePdf(file(), Drawing({ Pages() }, dies = { it == PdfBinder.DRAW })::link)
        assertThrows(RendererDied::class.java) { pdf.render(0, Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)) }
        // The pages beside it were asked for before the screen knew.
        assertThrows(RendererDied::class.java) { pdf.pageSize(1) }
        assertEquals(2, begun)
    }

    @Test
    fun `a process the system ended while it drew nothing is begun again, and draws on`() {
        val first = Drawing({ Pages() })
        val links = ArrayDeque(listOf(first, Drawing({ Pages() })))
        val pdf = RemotePdf(file()) { links.removeFirst().link() }
        first.alive = false

        assertEquals(PageSize(102, 200), pdf.pageSize(2))
        assertEquals(2 to listOf(0), begun to ends)
    }

    /** The screen says what it says of a process that died; an exception it does not know would end the app. */
    @Test
    fun `a document that is not opened again in the next process is given up like one that ended it`() {
        val next = listOf<() -> RemotePdf.Link>(
            Drawing({ throw IOException("no PDF") })::link,
            Drawing({ throw SecurityException("password") })::link,
            Drawing({ Pages() }, dies = { true })::link,
            { throw IllegalStateException("no process is to be had") },
        )
        for (again in next) {
            val first = Drawing({ Pages() })
            val links = ArrayDeque(listOf(first::link, again))
            val pdf = RemotePdf(file()) { links.removeFirst()() }
            first.alive = false

            assertFalse(assertThrows(RendererDied::class.java) { pdf.pageSize(0) }.ofPage)
            assertThrows(RendererDied::class.java) { pdf.pageSize(0) }
        }
    }

    @Test
    fun `the file of a document is let go with it`() {
        val file = file()
        val pdf = RemotePdf(file, Drawing({ Pages() })::link)
        assertTrue(file.fileDescriptor.valid())

        pdf.close()

        assertFalse(file.fileDescriptor.valid())
    }

    @Test
    fun `a page that never ends drawing ends the process`() {
        val ended = CountDownLatch(1)
        val stuck = object : PdfDocument by Pages() {
            override fun render(index: Int, bitmap: Bitmap) = check(ended.await(10, TimeUnit.SECONDS))
        }
        val binder = PdfBinder({ stuck }, ended::countDown, limitMs = 50)
        val pdf = RemotePdf(file()) { RemotePdf.Link(binder) {} }

        pdf.render(0, Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888))

        assertEquals(0, ended.count)
    }

    /** What the system does with a binding, for a process that has [document]. */
    private inner class System(private val document: PdfDocument? = null) : ContextWrapper(context) {
        val names = mutableListOf<String>()
        val bound = mutableListOf<ServiceConnection>()

        override fun bindIsolatedService(service: Intent, flags: Int, instanceName: String, executor: Executor, conn: ServiceConnection): Boolean {
            bound += conn
            require(instanceName.matches(Regex("[A-Za-z0-9_.]+"))) { "Illegal instanceName" }
            names += instanceName
            if (document == null) throw SecurityException("not now")
            conn.onServiceConnected(ComponentName(context, PdfService::class.java), PdfBinder({ document }, end = {}))
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            check(bound.remove(conn)) { "it is not bound" }
        }
    }

    @Test
    fun `each document has a process of its own, and one that ended is not kept bound, or the system would begin it over and over`() {
        val system = System(Pages())
        val file = folder.newFile()
        val (first, second) = List(2) { RemotePdf.open(system, file) }
        val (_, left) = system.bound.toList()
        assertEquals(2, system.names.toSet().size)
        first.close()

        left.onServiceDisconnected(ComponentName(context, PdfService::class.java))

        assertEquals(emptyList<ServiceConnection>(), system.bound)
        second.close()
    }

    @Test
    fun `without a process to draw in, the PDF is not said to be locked`() {
        assertThrows(RendererDied::class.java) { RemotePdf.open(System(), folder.newFile()) }
    }

    /** The process may read nothing of the app's, and no other app may ask it. */
    @Test
    fun `the process that draws is isolated, and is the app's alone`() {
        val service = context.packageManager.getServiceInfo(ComponentName(context, PdfService::class.java), PackageManager.GET_META_DATA)

        assertTrue(service.flags and ServiceInfo.FLAG_ISOLATED_PROCESS != 0)
        assertFalse(service.exported)
    }
}
