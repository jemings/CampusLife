package campuslife.android.ui

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Draws one PDF in a process of its own (#311): PdfRenderer is native code, and a file it cannot take may end the process it
 * runs in. This one has no permission and none of the app's files but the one it is handed, open to read. It ends with
 * its document, and the app that asked goes on.
 */
class PdfService : Service() {
    override fun onBind(intent: Intent): IBinder = PdfBinder(PlatformPdf::of, ::end)

    /** Whatever it still draws is for nobody. */
    override fun onDestroy() = end()

    private fun end() = Process.killProcess(Process.myPid())
}

/** The process that drew a PDF ended while it did: the document is not to be tried again but by the user. */
class RendererDied(cause: Throwable? = null) : IllegalStateException("the process that draws the PDF ended", cause)

/** A document of the process this is in, as [RemotePdf] asks for it. A call that takes [limitMs] never ends, and [end]s the process. */
internal class PdfBinder(
    private val open: (ParcelFileDescriptor) -> PdfDocument,
    private val end: () -> Unit,
    private val limitMs: Long = LIMIT_MS,
) : Binder() {
    private val watch = Executors.newSingleThreadScheduledExecutor { Thread(it, "pdf-watch").apply { isDaemon = true } }
    private var document: PdfDocument? = null

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code !in OPEN..DRAW || reply == null) return super.onTransact(code, data, reply, flags)
        val late = watch.schedule(end, limitMs, TimeUnit.MILLISECONDS)
        try {
            when (code) {
                OPEN -> opened(data, reply)
                SIZE -> answer(reply) { of -> of.pageSize(data.readInt()).let { listOf(it.width, it.height) } }
                DRAW -> answer(reply) { of -> draw(of, data.readInt(), data.readInt(), data.readInt(), SharedMemory.CREATOR.createFromParcel(data)) }
            }
        } finally {
            late.cancel(false)
        }
        return true
    }

    private fun opened(data: Parcel, reply: Parcel) {
        val descriptor = ParcelFileDescriptor.CREATOR.createFromParcel(data)
        try {
            document = open(descriptor)
            answer(reply) { listOf(it.pageCount) }
        } catch (_: SecurityException) {
            reply.writeInt(LOCKED)
        } catch (_: IOException) {
            reply.writeInt(FAILED)
        }
    }

    private fun answer(reply: Parcel, ask: (PdfDocument) -> List<Int>) {
        val said = try {
            ask(checkNotNull(document) { "no document is open" })
        } catch (_: RuntimeException) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        reply.writeInt(if (said == null) FAILED else DONE)
        said?.forEach(reply::writeInt)
    }

    /** Draws over the pixels [shared] holds, and leaves them in it. */
    private fun draw(of: PdfDocument, index: Int, width: Int, height: Int, shared: SharedMemory): List<Int> = shared.use {
        val pixels = shared.mapReadWrite()
        try {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(pixels)
            of.render(index, bitmap)
            pixels.rewind()
            bitmap.copyPixelsToBuffer(pixels)
            bitmap.recycle()
        } finally {
            SharedMemory.unmap(pixels)
        }
        emptyList()
    }

    companion object {
        const val OPEN = IBinder.FIRST_CALL_TRANSACTION
        const val SIZE = OPEN + 1
        const val DRAW = OPEN + 2
        const val DONE = 0
        const val LOCKED = 1
        const val FAILED = 2
        private const val LIMIT_MS = 30_000L
    }
}

/**
 * The document [file] drawn by a [PdfBinder] that [connect] reaches. [file] stays open until [close], so one deleted meanwhile
 * still reads. When the process there ends within a call, that throws [RendererDied]. One the system ended between two
 * calls did not end for the document, and is begun again.
 */
internal class RemotePdf(private val file: ParcelFileDescriptor, private val connect: () -> Link) : PdfDocument {
    /** A process that draws; [end] lets it go, and is called again to no effect. */
    class Link(val binder: IBinder, val end: () -> Unit)

    private var link: Link = connect()

    override val pageCount: Int = try {
        begin()
    } catch (failure: Exception) {
        link.end()
        throw failure
    }

    private fun begin(): Int = ask(PdfBinder.OPEN, { file.writeToParcel(it, 0) }) { it.readInt() }

    override fun pageSize(index: Int): PageSize = asked(PdfBinder.SIZE, { it.writeInt(index) }) { PageSize(it.readInt(), it.readInt()) }

    override fun render(index: Int, bitmap: Bitmap) {
        SharedMemory.create("pdf-page", bitmap.width * bitmap.height * BYTES_A_PIXEL).use { shared ->
            val pixels = shared.mapReadWrite()
            try {
                bitmap.copyPixelsToBuffer(pixels)
                val drawn = { data: Parcel ->
                    for (each in listOf(index, bitmap.width, bitmap.height)) data.writeInt(each)
                    shared.writeToParcel(data, 0)
                }
                asked(PdfBinder.DRAW, drawn) {}
                pixels.rewind()
                bitmap.copyPixelsFromBuffer(pixels)
            } finally {
                SharedMemory.unmap(pixels)
            }
        }
    }

    private fun <T> asked(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        if (!link.binder.isBinderAlive) {
            link.end()
            link = connect()
            begin()
        }
        return ask(code, write, read)
    }

    private fun <T> ask(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val (data, reply) = Parcel.obtain() to Parcel.obtain()
        try {
            write(data)
            link.binder.transact(code, data, reply, 0)
            return when (reply.readInt()) {
                PdfBinder.DONE -> read(reply)
                PdfBinder.LOCKED -> throw SecurityException("a password locks the PDF")
                else -> if (code == PdfBinder.OPEN) throw IOException("the PDF cannot be read") else throw IllegalStateException("the page cannot be drawn")
            }
        } catch (died: RemoteException) {
            throw RendererDied(died)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun close() {
        link.end()
        file.close()
    }

    companion object {
        private const val BYTES_A_PIXEL = 4
        private const val CONNECT_MS = 10_000L
        private val made = AtomicInteger()

        /** Opens [file] in a process of its own, throwing as [PlatformPdf.open] does, and [RendererDied] when there is none to have. */
        fun open(context: Context, file: File): PdfDocument {
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return try {
                RemotePdf(descriptor) { connect(context) }
            } catch (failure: Exception) {
                descriptor.close()
                throw failure
            }
        }

        private fun connect(context: Context): Link {
            val came = CompletableFuture<IBinder>()
            val ended = AtomicBoolean()
            val connection = object : ServiceConnection {
                /** The system would begin the service again as long as this is bound, over and over for a file that ends it. */
                fun end() {
                    if (ended.compareAndSet(false, true)) context.unbindService(this)
                }

                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    came.complete(service)
                }

                override fun onServiceDisconnected(name: ComponentName) = end()

                override fun onBindingDied(name: ComponentName) {
                    came.completeExceptionally(RendererDied())
                    end()
                }
            }
            val service = Intent(context, PdfService::class.java)
            try {
                if (!context.bindIsolatedService(service, Context.BIND_AUTO_CREATE, "pdf-${made.incrementAndGet()}", Runnable::run, connection)) throw RendererDied()
                return Link(came.get(CONNECT_MS, TimeUnit.MILLISECONDS), connection::end)
            } catch (failure: Exception) {
                connection.end()
                throw when (failure) {
                    is TimeoutException, is ExecutionException -> RendererDied(failure)
                    else -> failure
                }
            }
        }
    }
}
