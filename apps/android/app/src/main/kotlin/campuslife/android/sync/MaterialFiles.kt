package campuslife.android.sync

import campuslife.android.data.BlobFiles
import campuslife.android.data.HubCopies
import campuslife.android.data.isSha256
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The file a screen opens for a Blob (#76 decision 5): the original kept here, else the copy fetched before, else one
 * fetched from the Hub [hub] names now. A fetched copy is handed out only once its bytes hashed to the sha256 and are
 * on the disk under that name, so a viewer never reads bytes the Hub did not send for it.
 */
class MaterialFiles(
    private val originals: BlobFiles,
    private val copies: HubCopies,
    private val hub: () -> HubClient?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Where opening a Blob stands; the flow ends with [Ready] or [Unavailable]. */
    sealed interface Opened {
        data class Ready(val file: File) : Opened

        /** [bytes] of the Blob's [of] are here. */
        data class Progress(val bytes: Long, val of: Long) : Opened

        data class Unavailable(val reason: Reason) : Opened
    }

    enum class Reason {
        /** No Hub is paired to fetch from. */
        NOT_PAIRED,

        /** No answer of the Hub, or one this client cannot act on now. */
        OFFLINE,

        /** The Hub does not hold the Blob, as after a purge. */
        NOT_ON_HUB,

        /** The Hub refused the token; the sync's reissue mends that, not this. */
        UNAUTHORIZED,

        OTHER_HUB,

        /** The bytes never hashed to the sha256, or this device had no room or failed to write or name them. */
        DAMAGED,

        /** The copies were cleared, or the Blob's part pruned, while it came; opening again fetches it anew. */
        CLEARED,
    }

    /** A lock per Blob: two opens of one Blob never write one part, and a fetch never holds up an open of another. */
    private val fetching = ConcurrentHashMap<String, Mutex>()

    /**
     * Opens [sha256]; a name that is not a sha256 is [Reason.DAMAGED]. A fetch cut short leaves its part for the next
     * open to finish; a collector that stops waiting stops the fetch the same way.
     */
    fun open(sha256: String): Flow<Opened> = channelFlow {
        if (!isSha256(sha256)) {
            send(Opened.Unavailable(Reason.DAMAGED))
            return@channelFlow
        }
        val job = coroutineContext.job
        send(here(sha256) ?: fetching.getOrPut(sha256) { Mutex() }.withLock { opened(sha256, job) { trySend(it) } })
    }.conflate().flowOn(io)

    /** The user's "clear downloaded material": the originals kept here stay. */
    fun clear() = copies.clear()

    private fun here(sha256: String): Opened.Ready? =
        if (originals.has(sha256)) Opened.Ready(originals.file(sha256)) else copies.copy(sha256)?.let(Opened::Ready)

    /**
     * Fetches with the Hub [hub] names now, unless an open of the same Blob did meanwhile. When the part goes on the
     * way, the open starts over once, without fetching: what is here opens, else why nothing does.
     */
    private fun opened(sha256: String, job: Job, progress: (Opened.Progress) -> Unit): Opened {
        here(sha256)?.let { return it }
        val client = hub() ?: return Opened.Unavailable(Reason.NOT_PAIRED)
        return fetched(client, sha256, job, progress)
            ?: here(sha256)
            ?: Opened.Unavailable(if (hub() == null) Reason.NOT_PAIRED else Reason.CLEARED)
    }

    /** Null when a clear or prune took the part on the way. */
    private fun fetched(client: HubClient, sha256: String, job: Job, progress: (Opened.Progress) -> Unit): Opened? = try {
        fetch(client, sha256, job, progress)
    } catch (trouble: HubTrouble) {
        Opened.Unavailable(
            when (trouble) {
                is HubTrouble.NotReached, is HubTrouble.Unreadable -> Reason.OFFLINE
                is HubTrouble.OtherHub -> Reason.OTHER_HUB
            },
        )
    } catch (unkept: IOException) {
        Opened.Unavailable(Reason.DAMAGED)
    }

    private enum class Step { WHOLE, ELSEWHERE, NO_ROOM, NOT_WRITTEN }

    /**
     * Resumes the part from where it ends (D22). A part found not to start the Blob, by a 206 that starts elsewhere or
     * by its hash once whole, is dropped, and the Blob comes again from the start, once.
     */
    private fun fetch(client: HubClient, sha256: String, job: Job, progress: (Opened.Progress) -> Unit): Opened? {
        repeat(ATTEMPTS) {
            val from = copies.partLength(sha256)
            val step = when (val answer = client.blob(sha256, from) { write(sha256, from, it, job, progress) }) {
                is Answer.Ok -> answer.value
                is Answer.Refused -> when (answer.status) {
                    RANGE_NOT_SATISFIABLE -> Step.WHOLE
                    NOT_FOUND -> return Opened.Unavailable(Reason.NOT_ON_HUB)
                    UNAUTHORIZED -> return Opened.Unavailable(Reason.UNAUTHORIZED)
                    else -> return Opened.Unavailable(Reason.OFFLINE)
                }
            }
            when (step) {
                Step.NO_ROOM, Step.NOT_WRITTEN -> return Opened.Unavailable(Reason.DAMAGED)
                Step.ELSEWHERE -> copies.dropPart(sha256)
                Step.WHOLE -> when (copies.keep(sha256)) {
                    HubCopies.Kept.KEPT -> return copies.copy(sha256)?.let(Opened::Ready)
                    HubCopies.Kept.GONE -> return null
                    HubCopies.Kept.DIFFERENT -> Unit
                }
            }
        }
        return Opened.Unavailable(Reason.DAMAGED)
    }

    /** Bytes from the start of the Blob are its start whatever was asked; others must continue the part. */
    private fun write(sha256: String, from: Long, bytes: BlobBytes, job: Job, progress: (Opened.Progress) -> Unit): Step {
        if (bytes.start != from && bytes.start != 0L) return Step.ELSEWHERE
        if (!copies.makeRoom(sha256, bytes.size - bytes.start)) return Step.NO_ROOM
        progress(Opened.Progress(bytes.start, bytes.size))
        return try {
            copies.writePart(sha256, bytes.start) { out -> pump(bytes, out, job, progress) }
            Step.WHOLE
        } catch (lost: ConnectionLost) {
            throw lost
        } catch (unwritten: IOException) {
            Step.NOT_WRITTEN
        }
    }

    /** A read of the answer that fails, or ends before the Blob does, is the connection lost; the part keeps what came. */
    private fun pump(bytes: BlobBytes, out: OutputStream, job: Job, progress: (Opened.Progress) -> Unit) {
        val buffer = ByteArray(BUFFER_BYTES)
        var at = bytes.start
        while (at < bytes.size) {
            if (!job.isActive) throw CancellationException("the fetch of a Blob was cancelled")
            val read = try {
                bytes.body.read(buffer, 0, minOf(buffer.size.toLong(), bytes.size - at).toInt())
            } catch (failed: IOException) {
                throw ConnectionLost(failed.message, failed)
            }
            if (read < 0) throw ConnectionLost("the answer ended ${bytes.size - at} bytes short", null)
            out.write(buffer, 0, read)
            at += read
            progress(Opened.Progress(at, bytes.size))
        }
    }

    private class ConnectionLost(message: String?, cause: Throwable?) : IOException(message, cause)

    private companion object {
        const val UNAUTHORIZED = 401
        const val NOT_FOUND = 404
        const val RANGE_NOT_SATISFIABLE = 416

        /** The fetch that resumes the part, and one more from the start when the part turned out not to start the Blob. */
        const val ATTEMPTS = 2

        const val BUFFER_BYTES = 64 * 1024
    }
}
