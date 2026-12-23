package campuslife.android.sync

import campuslife.android.data.BlobFiles
import campuslife.android.data.HubCopies
import campuslife.android.data.isSha256
import java.io.File
import java.io.IOException
import java.io.OutputStream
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
import kotlinx.coroutines.withContext

/**
 * The file a screen opens for a Blob (#76 decision 5): the original kept here, else the copy fetched before, else one
 * fetched from the Hub [hub] names now. A fetched copy is handed out only once its bytes hashed to the sha256 and are
 * on the disk under that name, so a viewer never reads bytes the Hub did not send for it. Over a [metered] network, a
 * Blob with more than [largeBytes] still to come is fetched only when the open says so (#76 decision 4, D7). [metered]
 * has no default, so a graph that forgets it does not build.
 */
class MaterialFiles(
    private val originals: BlobFiles,
    private val copies: HubCopies,
    private val hub: () -> HubClient?,
    private val metered: () -> Boolean,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val largeBytes: Long = LARGE_BLOB_BYTES,
) {
    /** Where opening a Blob stands; the flow ends with [Ready], [Unavailable] or [Large]. */
    sealed interface Opened {
        /**
         * The Blob is [file]. A fetched copy may still go before it is read, to the most bytes, another fetch's room,
         * a prune or a clear; a reader that finds it gone opens again.
         */
        data class Ready(val file: File) : Opened

        /** [bytes] of the Blob's [of] are here. */
        data class Progress(val bytes: Long, val of: Long) : Opened

        data class Unavailable(val reason: Reason) : Opened

        /**
         * Over a metered network, [bytes] of the Blob were still to come, past the large size. The size comes with the
         * Hub's answer, so the request went and the answer was closed after its headers: none of its body was kept.
         */
        data class Large(val bytes: Long) : Opened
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

        /** The answer came from a Hub other than the one paired, as after it was restored elsewhere. */
        OTHER_HUB,

        /**
         * The bytes never hashed to the sha256, or this device failed to write or name them with room left on the
         * volume; opening again may do.
         */
        DAMAGED,

        /**
         * The volume lacks room for the rest of the Blob and [HubCopies.ROOM_MARGIN], or filled up while the Blob was
         * written; freeing space is what helps.
         */
        NO_ROOM,

        /** The copies were cleared, or the Blob's part pruned, while it came; opening again fetches it anew. */
        CLEARED,
    }

    /** What came of asking for the [overlay] of a page's handwriting. */
    sealed interface Overlay {
        /** The overlay is [file], which may go before it is read as [Opened.Ready] tells. */
        data class Here(val file: File) : Overlay

        /** It is over [MOST_OVERLAY_BYTES]: none of it was kept. */
        data object TooMuch : Overlay

        data class Unavailable(val reason: Reason) : Overlay
    }

    /**
     * How far an open goes for its Blob: [large] is the yes to a large one over a metered network, [most] the most bytes it
     * may have, and [aheadSince] and [beside] are as [HubCopies.fetching] has them.
     */
    private data class Terms(val large: Boolean, val most: Long = Long.MAX_VALUE, val aheadSince: Long? = null, val beside: String? = null)

    /** The Blob has more bytes than the open's [Terms.most]. */
    private class TooMuch : RuntimeException("the Blob is larger than the open takes")

    /** A held lock, and how many opens hold or wait for it. */
    private class BlobLock(val mutex: Mutex = Mutex(), var holders: Int = 0)

    /**
     * A lock per Blob, there while an open holds or waits for it: two opens of one Blob never write one part, and a
     * fetch holds up an open of another Blob only for the moment the folder names or deletes a file.
     */
    private val locks = HashMap<String, BlobLock>()

    /** How many Blobs have a lock now. */
    internal fun locksHeld(): Int = synchronized(locks) { locks.size }

    private suspend fun <T> locked(sha256: String, block: () -> T): T {
        val lock = synchronized(locks) { locks.getOrPut(sha256) { BlobLock() }.also { it.holders++ } }
        try {
            return lock.mutex.withLock { block() }
        } finally {
            synchronized(locks) { if (--lock.holders == 0) locks.remove(sha256) }
        }
    }

    /**
     * Opens [sha256]; a name that is not a sha256 is [Reason.DAMAGED]. A fetch cut short leaves its part for the next
     * open to finish; a collector that stops waiting stops the fetch the same way. [large] is the user's yes to a
     * large Blob over a metered network.
     */
    fun open(sha256: String, large: Boolean = false): Flow<Opened> = channelFlow {
        if (!isSha256(sha256)) {
            send(Opened.Unavailable(Reason.DAMAGED))
            return@channelFlow
        }
        val job = coroutineContext.job
        val terms = Terms(large)
        send(here(sha256, terms) ?: locked(sha256) { opened(sha256, terms, job) { trySend(it) } })
    }.conflate().flowOn(io)

    /**
     * Fetches [sha256], what the Hub drew of handwriting on the PDF [pdf], which never goes to make room for it. One fetched
     * ahead, for a page not on the screen, has [aheadSince], the [clears] as its document was opened. It makes nothing else
     * go either, and with no room for it, or once the copies were cleared since, it is unavailable. An overlay is never
     * large enough to ask of over a metered network, as [MOST_OVERLAY_BYTES] is less than that.
     */
    suspend fun overlay(sha256: String, pdf: String, aheadSince: Long?): Overlay = withContext(io) {
        if (!isSha256(sha256)) return@withContext Overlay.Unavailable(Reason.DAMAGED)
        val job = coroutineContext.job
        val since = aheadSince ?: clears()
        val terms = Terms(large = true, most = MOST_OVERLAY_BYTES, aheadSince, beside = pdf)
        val opened = try {
            here(sha256, terms) ?: locked(sha256) { opened(sha256, terms, job) {} }
        } catch (more: TooMuch) {
            return@withContext Overlay.TooMuch
        }
        when (opened) {
            is Opened.Ready -> if (opened.file.length() > MOST_OVERLAY_BYTES) Overlay.TooMuch else Overlay.Here(opened.file)
            is Opened.Unavailable -> {
                // Without a clear it was a prune: the sync dropped the last row that named the overlay.
                val pruned = opened.reason == Reason.CLEARED && clears() == since
                Overlay.Unavailable(if (pruned) Reason.NOT_ON_HUB else opened.reason)
            }
            is Opened.Large, is Opened.Progress -> error("an overlay ended as $opened")
        }
    }

    /**
     * The file of the overlay [sha256] when it is on this phone and not more than it draws; nothing is fetched, and one
     * fetched ahead is still the first to go. It may go before it is read, as [Opened.Ready] tells.
     */
    fun overlayHeld(sha256: String): File? = when {
        !isSha256(sha256) -> null
        originals.has(sha256) -> originals.file(sha256)
        else -> copies.copy(sha256)
    }?.takeIf { it.length() <= MOST_OVERLAY_BYTES }

    /** The page the overlay [sha256] lies on is on the screen: from now on its copy stays as long as another opened now. */
    fun overlaySeen(sha256: String) {
        copies.look(sha256)
    }

    /** How many times the copies were cleared. */
    fun clears(): Long = copies.clears

    /** The user's "clear downloaded material": the originals kept here stay. */
    fun clear() = copies.clear()

    /** The file of [sha256] here, opened now unless the [terms] are of one ahead of its need. */
    private fun here(sha256: String, terms: Terms): Opened.Ready? = when {
        originals.has(sha256) -> originals.file(sha256)
        terms.aheadSince != null -> copies.look(sha256)
        else -> copies.copy(sha256)
    }?.let(Opened::Ready)

    /**
     * Fetches with the Hub [hub] names now, unless an open of the same Blob did meanwhile. A fetch a clear or a prune
     * took ([HubCopies.Taken]) is not fetched again: what is here opens, else why nothing does.
     */
    private fun opened(sha256: String, terms: Terms, job: Job, progress: (Opened.Progress) -> Unit): Opened {
        here(sha256, terms)?.let { return it }
        val client = hub() ?: return Opened.Unavailable(Reason.NOT_PAIRED)
        return fetched(client, sha256, terms, job, progress)
            ?: here(sha256, terms)
            ?: Opened.Unavailable(if (hub() == null) Reason.NOT_PAIRED else Reason.CLEARED)
    }

    /** Null when a clear or prune took the fetch on the way. */
    private fun fetched(client: HubClient, sha256: String, terms: Terms, job: Job, progress: (Opened.Progress) -> Unit): Opened? = try {
        copies.fetching(sha256, terms.aheadSince, terms.beside) { fetch(client, it, terms, job, progress) }
    } catch (taken: HubCopies.Taken) {
        null
    } catch (full: HubCopies.NoPlace) {
        Opened.Unavailable(Reason.NO_ROOM)
    } catch (trouble: HubTrouble) {
        Opened.Unavailable(
            when (trouble) {
                is HubTrouble.NotReached, is HubTrouble.Unreadable -> Reason.OFFLINE
                is HubTrouble.OtherHub -> Reason.OTHER_HUB
            },
        )
    } catch (unkept: IOException) {
        Opened.Unavailable(failed())
    }

    /** Why writing, syncing or naming failed, as far as the user can act on it. */
    private fun failed(): Reason = if (copies.shortOfRoom()) Reason.NO_ROOM else Reason.DAMAGED

    private sealed interface Step {
        data object Whole : Step

        data object Elsewhere : Step

        data object NoRoom : Step

        data object NotWritten : Step

        data class Large(val bytes: Long) : Step
    }

    /**
     * Resumes the part from where it ends (D22). A part found not to start the Blob, by a 206 that starts elsewhere or
     * by its hash once whole, is dropped, and the Blob comes again from the start, once.
     */
    private fun fetch(client: HubClient, fetch: HubCopies.Fetch, terms: Terms, job: Job, progress: (Opened.Progress) -> Unit): Opened {
        repeat(ATTEMPTS) {
            fetch.check()
            val from = fetch.partLength()
            val step = when (val answer = client.blob(fetch.sha256, from) { write(fetch, from, it, terms, job, progress) }) {
                is Answer.Ok -> answer.value
                is Answer.Refused -> when (answer.status) {
                    RANGE_NOT_SATISFIABLE -> Step.Whole
                    NOT_FOUND -> return Opened.Unavailable(Reason.NOT_ON_HUB)
                    UNAUTHORIZED -> return Opened.Unavailable(Reason.UNAUTHORIZED)
                    else -> return Opened.Unavailable(Reason.OFFLINE)
                }
            }
            when (step) {
                is Step.Large -> return Opened.Large(step.bytes)
                Step.NoRoom -> return Opened.Unavailable(Reason.NO_ROOM)
                Step.NotWritten -> return Opened.Unavailable(failed())
                Step.Elsewhere -> fetch.dropPart()
                Step.Whole -> fetch.keep()?.let { return Opened.Ready(it) }
            }
        }
        return Opened.Unavailable(Reason.DAMAGED)
    }

    /**
     * Bytes from the start of the Blob are its start whatever was asked; others must continue the part. A fetch a clear
     * or prune took while the request was on its way ends here, before any question. A large rest over a metered
     * network is left unread unless the [terms] take it, and so is a Blob of more bytes than they have.
     */
    private fun write(fetch: HubCopies.Fetch, from: Long, bytes: BlobBytes, terms: Terms, job: Job, progress: (Opened.Progress) -> Unit): Step {
        fetch.check()
        if (bytes.size > terms.most) throw TooMuch()
        if (bytes.start != from && bytes.start != 0L) return Step.Elsewhere
        val toCome = bytes.size - bytes.start
        if (!terms.large && toCome > largeBytes && metered()) return Step.Large(toCome)
        if (!fetch.makeRoom(bytes.start, bytes.size)) return Step.NoRoom
        progress(Opened.Progress(bytes.start, bytes.size))
        return try {
            fetch.writePart(bytes.start) { out -> pump(bytes, out, fetch, job, progress) }
            Step.Whole
        } catch (lost: ConnectionLost) {
            throw lost
        } catch (unwritten: IOException) {
            Step.NotWritten
        }
    }

    /**
     * Writes the rest of the Blob, and stops at the next buffer once the fetch is taken. A read of the answer that
     * fails, or ends before the Blob does, is the connection lost; the part keeps what came.
     */
    private fun pump(bytes: BlobBytes, out: OutputStream, fetch: HubCopies.Fetch, job: Job, progress: (Opened.Progress) -> Unit) {
        val buffer = ByteArray(BUFFER_BYTES)
        var at = bytes.start
        while (at < bytes.size) {
            if (!job.isActive) throw CancellationException("the fetch of a Blob was cancelled")
            fetch.check()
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

    companion object {
        /**
         * The most bytes of an overlay this phone fetches and draws, 8 MiB. The app draws it in its own process, where a
         * recording may run, and cannot stop midway. It bounds the memory: with the Hub's renderer and PDFium on a PC, on
         * synthetic handwriting, 8 MiB (about 6,900 strokes of small writing on one page) took 175 MiB and 29 MiB took
         * 582 MiB. It does not bound the time, which goes by the area strokes of changing opacity cover: that page took
         * 0.8 s, and 1,000 such strokes across a page, 4.2 MiB, took 43 s. A phone was not measured (#53).
         */
        const val MOST_OVERLAY_BYTES = 8L * 1024 * 1024

        private const val UNAUTHORIZED = 401
        private const val NOT_FOUND = 404
        private const val RANGE_NOT_SATISFIABLE = 416

        /** The fetch that resumes the part, and one more from the start when the part turned out not to start the Blob. */
        private const val ATTEMPTS = 2

        private const val BUFFER_BYTES = 64 * 1024
    }
}
