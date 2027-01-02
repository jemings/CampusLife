package campuslife.android.data

import campuslife.android.agenda.ItemCreate
import campuslife.wire.Artifact
import campuslife.wire.ArtifactType
import campuslife.wire.AssignmentFields
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CachedEntity
import campuslife.wire.Capture
import campuslife.wire.CreateRelation
import campuslife.wire.EntityName
import campuslife.wire.Inbox
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import campuslife.wire.Proposal
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.Snapshot
import campuslife.wire.Suggestion
import campuslife.wire.SuggestionState
import campuslife.wire.TaskFields
import campuslife.wire.currentArtifact
import campuslife.wire.snapshotsOf
import campuslife.wire.wireJson
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The review seam (#64): the Inbox as shown, computed from the rows and never stored (D1), and the Item made of a Capture.
 * A Suggestion is shown and not decided here: the owner has no part yet that makes or takes one (#315). [files] holds the texts
 * other apps shared.
 */
class Review(private val owner: OwnerDevice, private val files: BlobFiles) {
    private val db = owner.db

    /**
     * One open Suggestion as shown. [pairAccepted] when one it conflicts with is accepted (decision 4). [snapshots] holds, by
     * sha256, what each web page Blob its web_snapshot and doc_path Locators rest on was fetched as, of those that have a
     * snapshot Artifact (decision 1, #76 PR3 decision 2). [extractions] holds, by sha256, the current extraction of each such
     * Blob that has one: its excerpt's text (#76 PR3). [patchedTitle] is the title of the Item a patch_item changes; null for
     * another action, or when that Item is not here. [carry] is what a carry_ink would copy; null for another action.
     */
    data class Card(
        val suggestion: Suggestion,
        val pairAccepted: Boolean,
        val snapshots: Map<String, Snapshot>,
        val patchedTitle: String? = null,
        val extractions: Map<String, Excerpts.Extraction> = emptyMap(),
        val carry: Carry? = null,
    )

    /**
     * What a carry_ink would copy (#17), by the layers this device was told of: the names of the two files, null for one
     * without a name here, the [pages] of the old edition with handwriting, and how many of them have handwriting in the
     * new edition too ([met]).
     */
    data class Carry(val from: String?, val to: String?, val pages: Int, val met: Int)

    /**
     * The Inbox as shown: the [cards] of the open Suggestions and the unclassified [captures], each the last written first,
     * and by the id of each Capture that holds texts another app shared, their sha256 ([textOf]). A value: it reads no
     * database, and any thread may read it.
     */
    class Shown internal constructor(
        val cards: List<Card>,
        val captures: List<Capture>,
        private val held: Set<String> = emptySet(),
        val texts: Map<String, List<String>> = emptyMap(),
    ) {
        /** Whether the Capture [id] waits for an Item to be made of it. */
        fun takes(id: String): Boolean = captures.any { it.id == id }

        /** Whether the Capture [id] is here, classified or not. */
        fun holds(id: String): Boolean = id in held
    }

    /** The Inbox, again each time the rows change; it is computed, and its Items read, on [Dispatchers.IO]. */
    fun observe(): Flow<Shown> = db.cache().observeInboxRows().map(::shownOf).flowOn(Dispatchers.IO)

    /**
     * Makes an Item of [kind] titled [title] from an unclassified Capture: the Item and an evidence Relation from it to the
     * Capture, which leaves the Inbox at once (decision 5). Its body is what the Capture says in words ([wordsOf]), as no list
     * shows the Capture's any more. Returns the Item's id, or null when the Capture is not unclassified, as after the first of
     * two presses. Makes nothing and throws an IOException while one of those texts cannot be read. An assignment is of
     * [courseId], and is not made when that course is in the trash or gone.
     */
    fun makeItem(captureId: String, title: String, kind: ItemKind, courseId: String? = null): String? {
        val fields = when (kind) {
            ItemKind.TASK -> TaskFields(Progress.PLANNED).toJson()
            ItemKind.ASSIGNMENT -> AssignmentFields(requireNotNull(courseId) { "an assignment has a course" }).toJson()
            ItemKind.OPPORTUNITY, ItemKind.NOTE -> JsonObject(emptyMap())
            else -> throw IllegalArgumentException("a Capture is not made a ${kind.value}")
        }
        require(title.isNotBlank()) { "an Item has a title" }
        return owner.write {
            if (!unclassified(captureId) || (kind in ItemCreate.OF_COURSE && !isHere(checkNotNull(courseId)))) return@write null
            val words = wordsOf(captureId).ifEmpty { null }?.let(::bodyOf)
            val item = createItem(ItemData(kind = kind, title = title, body = words, fields = fields))
            val relation = RelationData("item:$item", RelationType.EVIDENCE, "capture:$captureId")
            apply(CreateRelation(UUID.randomUUID().toString(), "${relation.from}|${relation.type.value}|${relation.to}", relation))
            item
        }
    }

    /** Whether the Capture [id] is here with a file, a note or an address of its own; one deleted for good is not. */
    fun hasWords(id: String): Boolean {
        val row = db.cache().get(EntityName.CAPTURE.value, id) ?: return false
        val capture = wireJson.decodeFromString(Capture.serializer(), row.data)
        return capture.userNote != null || capture.url != null || attachmentsOf(id).isNotEmpty()
    }

    /** The text of the original [sha256]; an IOException when it cannot be read. */
    fun textOf(sha256: String): String =
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(files.file(sha256).readBytes())).toString()

    /**
     * What the Capture an Item was made of says, when it is more than its body took ([bodyOf]); null when the body has all of it,
     * and for an Item made of none.
     */
    fun beyondBody(itemId: String): String? = db.cache().relationsFrom("item:$itemId").map { it.split('|') }
        .filter { (_, type, to) -> type == RelationType.EVIDENCE.value && to.startsWith(CAPTURE_REF) }
        .firstNotNullOfOrNull { (_, _, to) -> wordsOf(to.removePrefix(CAPTURE_REF)).takeIf(::isTooLong) }

    /** All that a Capture says in words: what the user noted, the texts another app shared, and the address, a blank line apart. */
    private fun wordsOf(captureId: String): String {
        val row = db.cache().get(EntityName.CAPTURE.value, captureId) ?: return ""
        val capture = wireJson.decodeFromString(Capture.serializer(), row.data)
        val texts = attachmentsOf(captureId).filter { it.role == AttachmentRole.TEXT }.map { textOf(it.blobSha256) }
        return (listOfNotNull(capture.userNote) + texts + listOfNotNull(capture.url)).joinToString("\n\n")
    }

    private fun attachmentsOf(captureId: String): List<Attachment> = db.cache().holding(EntityName.ATTACHMENT.value, captureId)
        .map { wireJson.decodeFromString(Attachment.serializer(), it.data) }
        .filter { it.captureId == captureId }

    /** Whether the Item [id] is here and not in the trash. */
    private fun isHere(id: String): Boolean =
        db.cache().get(EntityName.ITEM.value, id)?.let { wireJson.parseToJsonElement(it.data).jsonObject["deleted_at"] ?: JsonNull } == JsonNull

    /** Whether [captureId] is here and unclassified, as the Inbox decides it, read from that Capture's anchors alone. */
    private fun unclassified(captureId: String): Boolean {
        if (db.cache().get(EntityName.CAPTURE.value, captureId) == null) return false
        return Inbox.anchors(captureId, attachmentsOf(captureId)).none(db.cache()::reaches)
    }

    /** Reads, by id, the Items the shown cards need besides [cached]: the one each patch changes. */
    private fun shownOf(cached: List<CachedRow>): Shown {
        val (artifactRows, rows) = cached
            .map { CachedEntity(EntityName(it.entity), it.id, it.rev, wireJson.parseToJsonElement(it.data).jsonObject) }
            .partition { it.entity == EntityName.ARTIFACT }
        val artifacts = artifactRows.map { it.data }
        val snapshots = snapshotsOf(artifacts)
        val extractions = extractionsOf(artifacts)
        val inbox = Inbox.of(rows)
        val files = rows.filter { it.entity == EntityName.ATTACHMENT }.map { wireJson.decodeFromJsonElement(Attachment.serializer(), it.data) }.groupBy { it.captureId }
        val suggestions = rows.filter { it.entity == EntityName.SUGGESTION }.associateBy { it.id }
        val wanted = inbox.suggestions.mapNotNull { (it.proposal() as? Proposal.ItemPatch)?.id }
        val items = wanted.distinct().chunked(IDS_PER_QUERY)
            .flatMap { ids -> db.cache().rowsIn(EntityName.ITEM.value, ids) }
            .associate { it.id to wireJson.parseToJsonElement(it.data).jsonObject }

        fun accepted(id: String): Boolean =
            suggestions[id]?.let { wireJson.decodeFromJsonElement(Suggestion.serializer(), it.data) }?.state == SuggestionState.ACCEPTED

        fun card(suggestion: Suggestion): Card {
            val pages = suggestion.locators().mapNotNull(Excerpts::pageOf)
            return Card(
                suggestion = suggestion,
                pairAccepted = suggestion.conflictsWith.orEmpty().any(::accepted),
                snapshots = pages.mapNotNull { blob -> snapshots[blob]?.let { blob to it } }.toMap(),
                patchedTitle = (suggestion.proposal() as? Proposal.ItemPatch)?.let { items[it.id] }?.get("title")?.jsonPrimitive?.content,
                extractions = pages.mapNotNull { blob -> extractions[blob]?.let { blob to it } }.toMap(),
                carry = (suggestion.proposal() as? Proposal.InkCarry)?.let(::carryOf),
            )
        }
        return Shown(
            cards = inbox.suggestions.map(::card),
            // One whose originals were deleted for good says nothing any more, and nothing is made of it (D53).
            captures = inbox.captures.filter { it.id in files || it.userNote != null || it.url != null },
            held = rows.filter { it.entity == EntityName.CAPTURE }.mapTo(HashSet()) { it.id },
            texts = files.mapValues { (_, of) -> of.filter { it.role == AttachmentRole.TEXT }.map { it.blobSha256 } }.filterValues { it.isNotEmpty() },
        )
    }

    private fun carryOf(proposed: Proposal.InkCarry): Carry {
        val shelf = MaterialShelf(db)
        val drawn = Handwriting.layersIn(db.cache().layersOn(listOf(proposed.from, proposed.to)))
            .filter { it.adoptedBy == null && it.hasInk }
            .groupBy({ it.targetBlobSha256 }, { it.pageNumber })
        val (old, new) = listOf(proposed.from, proposed.to).map { drawn[it].orEmpty().toSet() }
        return Carry(shelf.named(proposed.from).name, shelf.named(proposed.to).name, old.size, (old intersect new).size)
    }

    companion object {
        /** Under SQLite's least limit of bound variables, 999. */
        private const val IDS_PER_QUERY = 500

        /**
         * The kinds an unclassified Capture is made into (decision 5), in the order a screen offers them: those the "할 일" list
         * shows with no date, and a note, which "노트" shows. An event and an exam need a date, which the Inbox does not ask for, and no
         * list shows an announcement with none or an organization.
         */
        val MADE_KINDS: Set<ItemKind> = setOf(ItemKind.TASK, ItemKind.ASSIGNMENT, ItemKind.OPPORTUNITY, ItemKind.NOTE)
    }
}

/**
 * The current extraction (currentArtifact) of each Blob among [artifacts]' extractions, by its sha256; one this build
 * cannot read counts as none.
 */
internal fun extractionsOf(artifacts: List<JsonObject>): Map<String, Excerpts.Extraction> =
    artifacts.filter { (it["artifact_type"] as? JsonPrimitive)?.content == ArtifactType.EXTRACTION.value }
        .groupBy { (it["subject_ref"] as? JsonPrimitive)?.content.orEmpty() }
        .filterKeys { it.startsWith(BLOB_REF) }
        .mapNotNull { (subject, rows) ->
            val current = currentArtifact(rows, subject, ArtifactType.EXTRACTION.value) ?: return@mapNotNull null
            try {
                val artifact = Artifact.read(current)
                subject.removePrefix(BLOB_REF) to Excerpts.Extraction(artifact.id, artifact.contentBlob)
            } catch (unreadable: IllegalArgumentException) {
                null
            }
        }
        .toMap()

private const val BLOB_REF = "blob:"
private const val CAPTURE_REF = "capture:"
