package campuslife.android.data

import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.CaptureCommit
import campuslife.wire.CaptureLink
import campuslife.wire.CaptureLinkType
import campuslife.wire.CapturedAtPrecision
import campuslife.wire.CloudPolicy
import campuslife.wire.CommitAttachment
import campuslife.wire.CommitCapture
import campuslife.wire.EntityName
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RelationType
import campuslife.wire.Timeline
import campuslife.wire.isUuid
import campuslife.wire.wireJson
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * The write seam for Captures (decision 5): ids, Blob files and the capture.commit are made in here. A Capture is the
 * owner's rows from the transaction in which it is finished; only one that still takes files, as a recording does, is
 * kept apart until then, in local_capture and local_attachment (D50).
 */
class Captures(private val owner: OwnerDevice, private val files: BlobFiles, private val clock: Clock) {
    private val db = owner.db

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

    /** Whether a Capture still takes files. */
    enum class Seal { OPEN, SEALED }

    /**
     * A Capture as the capture screen lists it (#3 PR8 review): where it came from and when; [open] while it takes files, and
     * [ofItem] when its files are about an Item, as what is recorded or photographed in a lecture is.
     */
    data class Listed(val id: String, val origin: Origin, val createdAt: Instant, val open: Boolean, val ofItem: Boolean = false)

    fun open(
        origin: Origin,
        links: List<CaptureLink> = emptyList(),
        categoryHint: String? = null,
        userNote: String? = null,
        url: String? = null,
    ): String {
        val draft = draftOf(newId(), clock.instant(), origin, links, categoryHint, userNote, url)
        owner.write { db.captures().add(LocalCapture(id = draft.id, draft = wireJson.encodeToString(CaptureCommit.serializer(), draft))) }
        return draft.id
    }

    private fun draftOf(
        id: String,
        createdAt: Instant,
        origin: Origin,
        links: List<CaptureLink>,
        categoryHint: String?,
        userNote: String?,
        url: String?,
    ): CaptureCommit {
        for (link in links) require(isItemRef(link.to)) { "a link names an item, not ${link.to}" }
        val draft = CaptureCommit(
            id = id,
            createdAt = createdAt,
            origin = origin,
            categoryHint = categoryHint,
            userNote = userNote,
            url = url,
            links = links,
            attachments = emptyList(),
        )
        return wireJson.decodeFromJsonElement(CaptureCommit.serializer(), wireJson.encodeToJsonElement(CaptureCommit.serializer(), draft).nfcStrings())
    }

    /**
     * Makes a finished Capture of [files] in one step: each is copied into the Blob store first, then the owner takes the
     * Capture in one transaction, so a process that dies on the way leaves no Capture. A caller that tries again after that
     * gives the same [id], one of [newId], each time, and one the owner took already is not taken again. Without [createdAt]
     * it was made now.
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
        // Asked before the files are copied in: a database made now lists the copies it finds as ones that lost their rows (#209).
        if (sealOf(id) == Seal.SEALED) return id
        val draft = draftOf(id, createdAt ?: clock.instant(), origin, links, categoryHint = null, userNote, url)
        this.files.put(files.map { it.open }) { kept ->
            owner.write { commit(draft.copy(attachments = files.zip(kept) { incoming, blob -> attachmentOf(blob, incoming.file) }, timeline = timeline)) }
        }
        return id
    }

    /** The Items a Capture made on this phone is linked to; none once it is gone, as a recording that held nothing is. */
    fun links(captureId: String): List<CaptureLink> {
        db.captures().get(captureId)?.let { return draft(it).links }
        val ends = db.cache().attachmentsOf(ids = emptyList(), captures = listOf(captureId), blobs = emptyList()).map { "$ATTACHMENT_REF${it.id}" }
        return (ends + "$CAPTURE_REF$captureId").flatMap(db.cache()::relationsFrom).map { it.split('|') }
            .filter { (_, type, to) -> type == RelationType.ABOUT.value && isItemRef(to) }
            .map { (_, _, to) -> CaptureLink(CaptureLinkType.ABOUT, to) }.distinct()
    }

    /** Copies [source] into the Blob store and adds it to the open Capture; returns the Attachment id. */
    fun addFile(captureId: String, source: InputStream, file: NewFile): String {
        requireOpen(captureId)
        return files.put(listOf({ source })) { (kept) ->
            owner.write {
                requireOpen(captureId)
                val attachment = attachmentOf(kept, file)
                val body = wireJson.encodeToString(CommitAttachment.serializer(), attachment)
                db.captures().addAttachment(LocalAttachment(attachment.id, captureId, db.captures().nextPosition(captureId), kept.sha256, body))
                attachment.id
            }
        }
    }

    private fun attachmentOf(kept: BlobFiles.Kept, file: NewFile): CommitAttachment {
        val name = file.filename?.takeIf(String::isNotEmpty)
        val canonical = name?.let { nfc(it) }
        return CommitAttachment(
            id = newId(),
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
    }

    /**
     * Finishes the Capture: its rows are there and its draft is gone, both or neither. Sealing again does nothing. A Capture
     * with no file, url or note is refused, as the contract has none: [discard] it instead.
     */
    fun seal(captureId: String, timeline: Timeline? = null) = owner.write {
        if (sealOf(captureId) == Seal.SEALED) return@write
        val capture = requireNotNull(db.captures().get(captureId)) { "no capture $captureId" }
        val attachments = db.captures().attachments(captureId).map { wireJson.decodeFromString(CommitAttachment.serializer(), it.body) }
        commit(draft(capture).copy(attachments = attachments, timeline = timeline))
        db.captures().remove(captureId)
    }

    /**
     * Has the owner take [capture]. It is linked to the Items that are there still: the owner refuses a link to one that is
     * gone for good, and what was captured must not wait for it.
     */
    private fun OwnerDevice.Writing.commit(capture: CaptureCommit) {
        require(capture.attachments.isNotEmpty() || capture.url != null || !capture.userNote.isNullOrEmpty()) {
            "capture ${capture.id} holds no file, url or note"
        }
        val links = capture.links.filter { db.cache().get(EntityName.ITEM.value, it.to.removePrefix(ITEM_REF)) != null }
        apply(CommitCapture(newId(), capture.copy(links = links)))
    }

    /** Drops an open Capture that holds no file, such as a recording that died as it began. */
    fun discard(captureId: String) = owner.write {
        requireOpen(captureId)
        check(db.captures().attachmentCount(captureId) == 0) { "capture $captureId holds files" }
        db.captures().remove(captureId)
    }

    /** The seal of the Capture, or null when there never was one. One that was finished and purged since is sealed. */
    fun sealOf(captureId: String): Seal? = when {
        db.captures().get(captureId) != null -> Seal.OPEN
        db.owner().createdContent(EntityName.CAPTURE.value, captureId) != null -> Seal.SEALED
        else -> null
    }

    /** How many files the open Capture holds. */
    fun fileCount(captureId: String): Int = db.captures().attachmentCount(captureId)

    /** The seq after the highest the open Capture's files of [role] hold, or 0 when it holds none. */
    fun nextSeq(captureId: String, role: AttachmentRole): Long = db.captures().attachments(captureId)
        .map { wireJson.decodeFromString(CommitAttachment.serializer(), it.body) }
        .filter { it.role == role }
        .maxOfOrNull { (it.seq ?: -1L) + 1 } ?: 0L

    /** The open Captures of [origin], oldest first. */
    fun openIds(origin: OriginType): List<String> = db.captures().all().filter { draft(it).origin.type == origin }.map { it.id }

    /** The Captures not finished yet and the latest [limit] of the others, the last made first, as they change; read on [Dispatchers.IO]. */
    fun observeRecent(limit: Int = RECENT): Flow<List<Listed>> = db.captures().observeRecent(limit).map { rows ->
        val ofItems = db.cache().capturesOfItems(rows.filterNot { it.open }.map { it.id }).toSet()
        rows.map { row ->
            if (row.open) {
                wireJson.decodeFromString(CaptureCommit.serializer(), row.json).let { Listed(it.id, it.origin, it.createdAt, open = true) }
            } else {
                wireJson.decodeFromString(Capture.serializer(), row.json).let { Listed(it.id, it.origin, it.createdAt, open = false, it.id in ofItems) }
            }
        }.sortedWith(compareByDescending(Listed::createdAt).thenByDescending(Listed::id))
    }.flowOn(Dispatchers.IO)

    private fun requireOpen(captureId: String) {
        val seal = requireNotNull(sealOf(captureId)) { "no capture $captureId" }
        check(seal == Seal.OPEN) { "capture $captureId is sealed; what comes after goes in a new Capture (D7)" }
    }

    private fun draft(row: LocalCapture): CaptureCommit = wireJson.decodeFromString(CaptureCommit.serializer(), row.draft)

    companion object {
        /** How many of the latest Captures the capture screen lists. */
        const val RECENT = 50

        /** The id of a Capture to be made. */
        fun newId(): String = UUID.randomUUID().toString()

        private const val ITEM_REF = "item:"
        private const val CAPTURE_REF = "capture:"
        private const val ATTACHMENT_REF = "attachment:"

        private fun isItemRef(ref: String): Boolean = ref.startsWith(ITEM_REF) && isUuid(ref.removePrefix(ITEM_REF))
    }
}
