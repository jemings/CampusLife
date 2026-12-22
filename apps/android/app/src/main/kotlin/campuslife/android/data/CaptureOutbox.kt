package campuslife.android.data

import campuslife.wire.AttachmentRole
import campuslife.wire.CaptureCommit
import campuslife.wire.CaptureLink
import campuslife.wire.CapturedAtPrecision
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

    /** Whether a Capture still takes files, as its row's seal column says. */
    enum class Seal(val column: String) { OPEN("open"), SEALED("sealed") }

    data class CaptureView(val id: String, val sealed: Boolean, val transfer: CaptureTransfer, val attachments: Int)

    /**
     * A Capture as the capture screen lists it (#3 PR8 review): where it came from, when, and its transfer state, null
     * while it is open and so on no way to the Hub.
     */
    data class Listed(val id: String, val origin: Origin, val createdAt: Instant, val transfer: CaptureTransfer?)

    /** The transfer state of a Capture (D1), read from its Blobs and its capture.commit. */
    enum class CaptureTransfer { PENDING, UPLOADING, RETRY_WAIT, COMMITTED, NEEDS_ATTENTION, PREVIOUS_HUB }

    fun open(
        origin: Origin,
        links: List<CaptureLink> = emptyList(),
        categoryHint: String? = null,
        userNote: String? = null,
        url: String? = null,
    ): String = add(newId(), createdAt = null, origin, links, categoryHint, userNote, url)

    /** Holding the transaction when there is one: writes the open Capture [id]; returns the id. */
    private fun add(
        id: String,
        createdAt: Instant?,
        origin: Origin,
        links: List<CaptureLink>,
        categoryHint: String?,
        userNote: String?,
        url: String?,
    ): String {
        for (link in links) require(ITEM_REF.matches(link.to)) { "a link names an item, not ${link.to}" }
        val draft = CaptureCommit(
            id = id,
            createdAt = createdAt ?: clock.instant(),
            origin = origin,
            categoryHint = categoryHint,
            userNote = userNote,
            url = url,
            links = links,
            attachments = emptyList(),
        )
        val text = wireJson.encodeToJsonElement(CaptureCommit.serializer(), draft).nfcStrings().toString()
        db.captures().add(LocalCapture(draft.id, Seal.OPEN.column, text))
        return draft.id
    }

    /**
     * Makes a sealed Capture of [files] in one step: each is copied into the Blob store first, then the Capture, its
     * files and its seal are written in one transaction, so a process that dies on the way leaves no Capture. A caller
     * that tries again after that gives the same [id], one of [newId], each time. Without [createdAt] it was made now.
     */
    fun capture(
        origin: Origin,
        files: List<Incoming>,
        links: List<CaptureLink> = emptyList(),
        url: String? = null,
        userNote: String? = null,
        timeline: Timeline? = null,
        id: String = newId(),
        createdAt: Instant? = null,
    ): String {
        // A database made here lists the copies it finds as ones that lost their rows (#209): none of these is there yet.
        db.openHelper.writableDatabase
        this.files.put(files.map { it.open }) { kept ->
            db.inTransaction {
                add(id, createdAt, origin, links, categoryHint = null, userNote = userNote, url = url)
                for ((incoming, blob) in files.zip(kept)) keep(id, blob, incoming.file)
                queueSeal(id, timeline)
            }
        }
        afterCommit(wrote)
        return id
    }

    /** The links of a Capture made on this device; none once it is gone, as a recording that held nothing is. */
    fun links(captureId: String): List<CaptureLink> =
        db.captures().get(captureId)?.let { wireJson.decodeFromString(CaptureCommit.serializer(), it.draft).links }.orEmpty()

    /** Copies [source] into the Blob store and adds it to the open Capture; returns the Attachment id. */
    fun addFile(captureId: String, source: InputStream, file: NewFile): String {
        requireOpen(captureId)
        val id = files.put(listOf({ source })) { (kept) ->
            db.inTransaction {
                requireOpen(captureId)
                keep(captureId, kept, file)
            }
        }
        afterCommit(wrote)
        return id
    }

    /** Holding the transaction: adds the copy [kept] to the open Capture as [file]; returns the Attachment id. */
    private fun keep(captureId: String, kept: BlobFiles.Kept, file: NewFile): String {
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
        val body = wireJson.encodeToString(CommitAttachment.serializer(), attachment)
        val position = db.captures().attachmentCount(captureId)
        db.captures().addAttachment(LocalAttachment(attachment.id, captureId, position, kept.sha256, body))
        db.blobs().addIfAbsent(BlobRow(kept.sha256, kept.size, TransferState.WAITING.column))
        return attachment.id
    }

    /**
     * Seals the Capture; its capture.commit goes out once every Blob is stored (decision 6). Sealing again does nothing.
     * A Capture with no file, url or note is refused, as the Hub would refuse it: [discard] it instead.
     */
    fun seal(captureId: String, timeline: Timeline? = null) {
        if (db.inTransaction { queueSeal(captureId, timeline) }) afterCommit(wrote)
    }

    /** Holding the transaction; false when the Capture was sealed already. */
    private fun queueSeal(captureId: String, timeline: Timeline?): Boolean {
        val capture = requireNotNull(db.captures().get(captureId)) { "no capture $captureId" }
        if (capture.seal == Seal.SEALED.column) return false
        val draft = wireJson.decodeFromString(CaptureCommit.serializer(), capture.draft)
        val attachments = db.captures().attachments(captureId)
            .map { wireJson.decodeFromString(CommitAttachment.serializer(), it.body) }
        // The Hub refuses an empty note (minLength), as it refuses no note.
        require(attachments.isNotEmpty() || draft.url != null || !draft.userNote.isNullOrEmpty()) {
            "capture $captureId holds no file, url or note"
        }
        db.captures().setSeal(captureId, Seal.SEALED.column)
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

    /** The seal of the Capture, or null when there is no such Capture. */
    fun sealOf(captureId: String): Seal? = db.captures().get(captureId)?.let { row -> Seal.entries.single { it.column == row.seal } }

    /** How many files the Capture holds. */
    fun fileCount(captureId: String): Int = db.captures().attachmentCount(captureId)

    /** The seq after the highest the Capture's files of [role] hold, or 0 when it holds none. */
    fun nextSeq(captureId: String, role: AttachmentRole): Long = db.captures().attachments(captureId)
        .map { wireJson.decodeFromString(CommitAttachment.serializer(), it.body) }
        .filter { it.role == role }
        .maxOfOrNull { (it.seq ?: -1L) + 1 } ?: 0L

    /** The open Captures of [origin], oldest first. */
    fun openIds(origin: OriginType): List<String> = db.captures().withSeal(Seal.OPEN.column)
        .filter { wireJson.decodeFromString(CaptureCommit.serializer(), it.draft).origin.type == origin }
        .map { it.id }

    fun observe(): Flow<List<CaptureView>> = db.captures().observeSummaries().map { rows -> rows.map(::view) }

    /**
     * How many sealed Captures a pass has still to send, as they change: not those that wait on the user, nor an open one,
     * whose capture.commit goes only after its seal.
     */
    fun observeToSend(): Flow<Int> = db.captures().observeToSend()

    /** How many Captures wait on the user ([CaptureTransfer.NEEDS_ATTENTION]), as they change. */
    fun observeNeedingAttention(): Flow<Int> = db.captures().observeNeedingAttention()

    /** Every Capture that waits on the user, then the rest of the latest [limit], each newest first, as they change. */
    fun observeRecent(limit: Int = RECENT): Flow<List<Listed>> = db.captures().observeRecent(limit).map { rows -> rows.map(::listed) }

    /** What [observeRecent] follows, as it is now. */
    fun recent(limit: Int = RECENT): List<Listed> = db.captures().recent(limit).map(::listed)

    /** The Captures as they are now, in the order they were made; [observe] follows them instead. */
    fun views(): List<CaptureView> = db.captures().summaries().map(::view)

    private fun requireOpen(captureId: String) {
        val capture = requireNotNull(db.captures().get(captureId)) { "no capture $captureId" }
        check(capture.seal == Seal.OPEN.column) { "capture $captureId is sealed; what comes after goes in a new Capture (D7)" }
    }

    private fun view(row: CaptureSummary) = CaptureView(row.id, row.seal == Seal.SEALED.column, transferOf(row), row.attachments)

    private fun listed(row: CaptureSummary): Listed {
        val draft = wireJson.decodeFromString(CaptureCommit.serializer(), row.draft)
        return Listed(row.id, draft.origin, draft.createdAt, transferOf(row).takeIf { row.seal == Seal.SEALED.column })
    }

    private fun transferOf(row: CaptureSummary): CaptureTransfer {
        val commit = row.commitState?.let(TransferState::of)
        return when {
            commit == TransferState.REJECTED -> CaptureTransfer.NEEDS_ATTENTION
            commit == TransferState.PREVIOUS_HUB -> CaptureTransfer.PREVIOUS_HUB
            commit != null && commit in COMMITTED -> CaptureTransfer.COMMITTED
            row.retrying > 0 -> CaptureTransfer.RETRY_WAIT
            row.uploading > 0 || commit == TransferState.PENDING -> CaptureTransfer.UPLOADING
            else -> CaptureTransfer.PENDING
        }
    }

    companion object {
        /** How many of the latest Captures the capture screen lists, besides the older ones that wait on the user. */
        const val RECENT = 50

        /** The id of a Capture to be made. */
        fun newId(): String = UUID.randomUUID().toString()

        /** Whether [text] is an id, as [newId] makes them. */
        fun isId(text: String): Boolean = ID.matches(text)

        private val COMMITTED = setOf(TransferState.ACKED, TransferState.PULLING, TransferState.SETTLED)
        private val ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        private val ITEM_REF = Regex("item:${ID.pattern}")
    }
}
