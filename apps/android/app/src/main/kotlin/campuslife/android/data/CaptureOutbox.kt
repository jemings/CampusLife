package campuslife.android.data

import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureCommit
import campuslife.wire.CapturedAtPrecision
import campuslife.wire.CaptureLink
import campuslife.wire.CloudPolicy
import campuslife.wire.CommitAttachment
import campuslife.wire.CommitCapture
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Timeline
import campuslife.wire.wireJson
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The write seam for Captures (decision 5): ids, Blob files and the capture.commit are made in here. [wrote] runs
 * after each file added and each seal, once what a pass sends for it is stored.
 */
class CaptureOutbox(
    private val db: CampusLifeDatabase,
    private val files: BlobFiles,
    private val clock: Clock,
    private val wrote: () -> Unit = {},
) {
    /** One file of a Capture; [filename] is the name as received. */
    data class NewFile(
        val role: AttachmentRole,
        val cloudPolicy: CloudPolicy,
        val filename: String? = null,
        val declaredMime: String? = null,
        val seq: Long? = null,
        val capturedAt: Instant? = null,
        val capturedAtPrecision: CapturedAtPrecision? = null,
        val capturedMonoNs: Long? = null,
    )

    /** A file to copy in: [open] is called once, as its turn comes. */
    class Incoming(val open: () -> InputStream, val file: NewFile)

    data class CaptureView(val id: String, val sealed: Boolean, val transfer: CaptureTransfer, val attachments: Int)

    /** The transfer state of a Capture (D1), read from its Blobs and its capture.commit. */
    enum class CaptureTransfer { PENDING, UPLOADING, RETRY_WAIT, COMMITTED, NEEDS_ATTENTION, PREVIOUS_HUB }

    fun open(
        origin: Origin,
        links: List<CaptureLink> = emptyList(),
        categoryHint: String? = null,
        userNote: String? = null,
        url: String? = null,
    ): String {
        for (link in links) require(ITEM_REF.matches(link.to)) { "a link names an item, not ${link.to}" }
        val draft = CaptureCommit(
            id = UUID.randomUUID().toString(),
            createdAt = clock.instant(),
            origin = origin,
            categoryHint = categoryHint,
            userNote = userNote,
            url = url,
            links = links,
            attachments = emptyList(),
        )
        val text = wireJson.encodeToJsonElement(CaptureCommit.serializer(), draft).nfcStrings().toString()
        db.captures().add(LocalCapture(draft.id, OPEN, text))
        return draft.id
    }

    /**
     * Makes a sealed Capture of [files] in one step: each is copied into the Blob store first, then the Capture, its
     * files and its seal are written in one transaction, so a process that dies on the way leaves no Capture.
     */
    fun capture(
        origin: Origin,
        files: List<Incoming>,
        links: List<CaptureLink> = emptyList(),
        url: String? = null,
    ): String = TODO("#3 PR8")

    /** The links of a Capture made on this device. */
    fun links(captureId: String): List<CaptureLink> = TODO("#3 PR8")

    /** Copies [source] into the Blob store and adds it to the open Capture; returns the Attachment id. */
    fun addFile(captureId: String, source: InputStream, file: NewFile): String {
        requireOpen(captureId)
        val kept = files.put(source)
        val name = file.filename?.takeIf(String::isNotEmpty)
        val canonical = name?.let { nfc(it) }
        val attachment = CommitAttachment(
            id = UUID.randomUUID().toString(),
            blobSha256 = kept.sha256,
            role = file.role,
            seq = file.seq,
            originalFilename = canonical,
            originalFilenameRaw = name?.takeIf { it != canonical },
            declaredMime = file.declaredMime,
            capturedAt = file.capturedAt,
            capturedAtPrecision = file.capturedAtPrecision,
            capturedMonoNs = file.capturedMonoNs,
            cloudPolicy = file.cloudPolicy,
        )
        db.inTransaction {
            requireOpen(captureId)
            val body = wireJson.encodeToString(CommitAttachment.serializer(), attachment)
            val position = db.captures().attachmentCount(captureId)
            db.captures().addAttachment(LocalAttachment(attachment.id, captureId, position, kept.sha256, body))
            db.blobs().addIfAbsent(BlobRow(kept.sha256, kept.size, TransferState.WAITING.column))
        }
        wrote()
        return attachment.id
    }

    /**
     * Seals the Capture; its capture.commit goes out once every Blob is stored (decision 6). Sealing again does nothing.
     * A Capture with no file, url or note is refused, as the Hub would refuse it: [discard] it instead.
     */
    fun seal(captureId: String, timeline: Timeline? = null) {
        if (db.inTransaction { queueSeal(captureId, timeline) }) wrote()
    }

    /** Holding the transaction; false when the Capture was sealed already. */
    private fun queueSeal(captureId: String, timeline: Timeline?): Boolean {
        val capture = requireNotNull(db.captures().get(captureId)) { "no capture $captureId" }
        if (capture.seal == SEALED) return false
        val draft = wireJson.decodeFromString(CaptureCommit.serializer(), capture.draft)
        val attachments = db.captures().attachments(captureId)
            .map { wireJson.decodeFromString(CommitAttachment.serializer(), it.body) }
        // The Hub refuses an empty note (minLength), as it refuses no note.
        require(attachments.isNotEmpty() || draft.url != null || !draft.userNote.isNullOrEmpty()) {
            "capture $captureId holds no file, url or note"
        }
        db.captures().setSeal(captureId, SEALED)
        val commit = draft.copy(attachments = attachments, timeline = timeline)
        db.enqueue(CommitCapture(UUID.randomUUID().toString(), commit), TransferState.HELD)
        db.settleHeldCommits()
        return true
    }

    /** Drops an open Capture that holds no file, such as a recording that died as it began. */
    fun discard(captureId: String) = db.inTransaction {
        requireOpen(captureId)
        check(db.captures().attachmentCount(captureId) == 0) { "capture $captureId holds files" }
        db.captures().remove(captureId)
    }

    /** Whether the Capture is there and still takes files. */
    fun isOpen(captureId: String): Boolean = db.captures().get(captureId)?.seal == OPEN

    /** How many files the Capture holds. */
    fun fileCount(captureId: String): Int = db.captures().attachmentCount(captureId)

    /** The seq after the highest the Capture's files of [role] hold, or 0 when it holds none. */
    fun nextSeq(captureId: String, role: AttachmentRole): Long = db.captures().attachments(captureId)
        .map { wireJson.decodeFromString(CommitAttachment.serializer(), it.body) }
        .filter { it.role == role }
        .maxOfOrNull { (it.seq ?: -1L) + 1 } ?: 0L

    /** The open Captures of [origin], oldest first. */
    fun openIds(origin: OriginType): List<String> = db.captures().withSeal(OPEN)
        .filter { wireJson.decodeFromString(CaptureCommit.serializer(), it.draft).origin.type == origin }
        .map { it.id }

    fun observe(): Flow<List<CaptureView>> = db.captures().observeSummaries().map { rows -> rows.map(::view) }

    private fun requireOpen(captureId: String) {
        val capture = requireNotNull(db.captures().get(captureId)) { "no capture $captureId" }
        check(capture.seal == OPEN) { "capture $captureId is sealed; what comes after goes in a new Capture (D7)" }
    }

    private fun view(row: CaptureSummary) = CaptureView(row.id, row.seal == SEALED, transferOf(row), row.attachments)

    private fun transferOf(row: CaptureSummary): CaptureTransfer {
        val commit = row.commitState?.let(TransferState::of)
        return when {
            commit == TransferState.REJECTED -> CaptureTransfer.NEEDS_ATTENTION
            commit != null && commit in COMMITTED -> CaptureTransfer.COMMITTED
            row.retrying > 0 -> CaptureTransfer.RETRY_WAIT
            row.uploading > 0 || commit == TransferState.PENDING -> CaptureTransfer.UPLOADING
            else -> CaptureTransfer.PENDING
        }
    }

    private companion object {
        const val OPEN = "open"
        const val SEALED = "sealed"
        val COMMITTED = setOf(TransferState.ACKED, TransferState.PULLING, TransferState.SETTLED)
        val ITEM_REF = Regex("item:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    }
}
