package campuslife.android.data

import campuslife.wire.AcceptForm
import campuslife.wire.AcceptSuggestion
import campuslife.wire.Artifact
import campuslife.wire.ArtifactType
import campuslife.wire.Attachment
import campuslife.wire.CachedEntity
import campuslife.wire.Capture
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.CreateRelation
import campuslife.wire.DismissSuggestion
import campuslife.wire.Edits
import campuslife.wire.EntityName
import campuslife.wire.Inbox
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.Mutation
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Proposal
import campuslife.wire.RejectReason
import campuslife.wire.Relation
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.Snapshot
import campuslife.wire.Suggestion
import campuslife.wire.SuggestionState
import campuslife.wire.currentArtifact
import campuslife.wire.snapshotsOf
import campuslife.wire.wireJson
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The review seam (#64): the Inbox as shown, and the decisions on it, each a Mutation queued as [UserData]'s writes
 * are. What it shows is the cache with this device's Mutations of Suggestions and its unfinished creates of Relations
 * laid over it; a card's decision is read from those two alone, never stored (D1). Times show in [zone]. [wrote] runs
 * after each call that queued a Mutation, once it is queued. [feed] is how much of the feed the cache holds.
 */
class Review(
    private val db: CampusLifeDatabase,
    private val zone: ZoneId,
    private val feed: StateFlow<FeedRead> = MutableStateFlow(FeedRead.WHOLE),
    private val wrote: () -> Unit = {},
) {
    /** Where a card's decision stands. */
    sealed interface Decision {
        data object Open : Decision

        /** Queued, or applied and not pulled yet: decided no more, as a queued decision is not taken back (decision 12). */
        data object Sending : Decision

        /**
         * The Hub refused this device's last decision, which is made again as a new Mutation (decision 8); [edited] when
         * it was an accept with changes, which that new one starts without.
         */
        data class Refused(val reason: RejectReason?, val edited: Boolean = false) : Decision

        /** [item] is the Item accepting made, as cached; null when accepting made none, or before its row came. */
        data class Accepted(val item: MadeItem?) : Decision

        data object Dismissed : Decision

        data object Superseded : Decision
    }

    /** The title and kind of the Item an accept made (decision 3). */
    data class MadeItem(val title: String, val kind: ItemKind)

    /**
     * One Suggestion as shown. [form] is null for one that is only dismissed. [pairAccepted] when one it conflicts with is
     * accepted, by the Hub or by a decision of this device on its way (decision 4). [snapshots] holds, by sha256, what
     * each web page Blob its web_snapshot and doc_path Locators rest on was fetched as, of those whose snapshot Artifact
     * is cached (decision 1, #76 PR3 decision 2). [extractions] holds, by sha256, the current extraction of each such
     * Blob that has one: its excerpt's text (#76 PR3).
     * [patchedTitle] is the title of the Item a patch_item changes, as cached; null for another action, or when that
     * Item is not cached. [carry] is what a carry_ink would copy; null for another action.
     */
    data class Card(
        val suggestion: Suggestion,
        val decision: Decision,
        val pairAccepted: Boolean,
        val form: AcceptForm?,
        val snapshots: Map<String, Snapshot>,
        val patchedTitle: String? = null,
        val extractions: Map<String, Excerpts.Extraction> = emptyMap(),
        val carry: Carry? = null,
    ) {
        /**
         * The Item an accepted card leads to: the one accepting made, or the one its patch changed, whether or not this
         * device has it yet (an accept another device made shows [Decision.Accepted] with no item); null until accepted.
         */
        val acceptedItemId: String?
            get() = if (decision is Decision.Accepted) suggestion.createdItemId ?: (suggestion.proposal() as? Proposal.ItemPatch)?.id else null
    }

    /**
     * What a carry_ink would copy (#17), by the layers this device was told of: the names of the two files, null for one
     * without a name here, the [pages] of the old edition with handwriting, and how many of them have handwriting in the
     * new edition too ([met]).
     */
    data class Carry(val from: String?, val to: String?, val pages: Int, val met: Int)

    /**
     * The Inbox as shown: the [cards] of the open Suggestions and the unclassified [captures], each the last written
     * first, and the cards of the Suggestions this device [decided] that are no longer open, the last decided first, as
     * many as the Outbox keeps of its decisions and at most [Inbox.ROWS] (decision 3). A decision the Hub refused is
     * not one this device decided: its card stays open while it takes a decision again. A value: it reads no database,
     * and any thread may read it.
     */
    class Shown internal constructor(
        val cards: List<Card>,
        val captures: List<Capture>,
        val decided: List<Card>,
        private val seqs: Map<String, Long> = emptyMap(),
        /** The Captures cached. */
        private val held: Set<String> = emptySet(),
        /** Whether the feed was read to its end, so that what is missing is gone. */
        private val whole: Boolean = true,
        private val cardOf: (String) -> Card?,
    ) {
        private val lock = Any()

        /**
         * The seq of the last Mutation the Outbox holds of a decision on the Suggestion or the Capture [id]: an accept or
         * a dismiss, or the evidence Relation of an Item made of the Capture. 0 when it holds none.
         */
        fun seqOf(id: String): Long = seqs[id] ?: 0L

        /**
         * The card of any cached Suggestion, a decided one too. The Item an accept made, and the Item a patch changes,
         * are known for the cards shown and the Suggestions this device decided; another card's [Card.form] is judged
         * within the patch's set, its [Card.patchedTitle], [Card.carry] and
         * [Decision.Accepted.item] are null.
         */
        fun card(suggestionId: String): Card? = synchronized(lock) { cardOf(suggestionId) }

        /** Whether the Suggestion or the Capture [id] is cached, however it was decided. */
        fun holds(id: String): Boolean = id in held || card(id) != null

        /**
         * Whether the Suggestion or the Capture [id] is missing here while the cache may still lack rows the Hub has, as
         * when it is read again after an epoch change (D24): it is not known to be gone.
         */
        fun awaits(id: String): Boolean = !whole && !holds(id)
    }

    /** The Inbox, again each time the cache or the Outbox changes; it is computed, and its Items read, on [Dispatchers.IO]. */
    fun observe(): Flow<Shown> =
        feed.over(db.outbox().observeReviewLayers()) { layers, read -> shownOf(layers, whole = read == FeedRead.WHOLE) }.flowOn(Dispatchers.IO)

    /**
     * Accepts an open Suggestion, or one whose last decision was refused, with the edits [changes] make (decision 2);
     * false when it takes no decision now, as when it is no longer cached. One only dismissed is refused, and so are
     * changes the form judges [Edits.Invalid].
     */
    fun accept(suggestionId: String, changes: Map<Cell, CellValue> = emptyMap()): Boolean = decide(suggestionId) { suggestion ->
        val item = (suggestion.proposal() as? Proposal.ItemPatch)?.let { db.cache().get(ITEM, it.id) }
        val form = requireNotNull(AcceptForm.of(suggestion, zone, item?.let { wireJson.parseToJsonElement(it.data).jsonObject })) {
            "suggestion ${suggestion.id} is only dismissed"
        }
        val edits = form.edits(changes)
        require(edits is Edits.Ok) { "the form judged $edits; it is shown before an accept" }
        AcceptSuggestion(UUID.randomUUID().toString(), suggestion.id, edits.edits)
    }

    /** Dismisses an open Suggestion, or one whose last decision was refused; false when it takes no decision now. */
    fun dismiss(suggestionId: String): Boolean = decide(suggestionId) { DismissSuggestion(UUID.randomUUID().toString(), it.id) }

    /**
     * Makes an Item of [kind] titled [title] from an unclassified Capture: the Item and an evidence Relation from it to the
     * Capture, which leaves the Inbox at once (decision 5). Returns the Item's id, or null when the Capture is not
     * unclassified, as after the first of two presses.
     */
    fun makeItem(captureId: String, title: String, kind: ItemKind): String? {
        require(kind in MADE_KINDS) { "a Capture is not made a ${kind.value}" }
        require(title.isNotBlank()) { "an Item has a title" }
        val made = db.inTransaction {
            if (!unclassified(captureId)) return@inTransaction null
            val item = db.queueCreate(ItemData(kind = kind, title = title, fields = JsonObject(emptyMap())))
            val relation = RelationData("item:$item", RelationType.EVIDENCE, "$CAPTURE_REF$captureId")
            val id = "${relation.from}|${relation.type.value}|${relation.to}"
            db.enqueue(CreateRelation(UUID.randomUUID().toString(), id, relation), TransferState.PENDING)
            item
        }
        if (made != null) afterCommit(wrote)
        return made
    }

    private fun decide(suggestionId: String, mutation: (Suggestion) -> Mutation): Boolean {
        val queued = db.inTransaction {
            val cached = db.cache().get(SUGGESTION, suggestionId) ?: return@inTransaction false
            val suggestion = wireJson.decodeFromString(Suggestion.serializer(), cached.data)
            val last = db.outbox().lastOf(SUGGESTION, suggestionId)
            val decision = decisionOf(suggestion, last?.state, last?.result, last?.body) { null }
            if (decision != Decision.Open && decision !is Decision.Refused) return@inTransaction false
            db.enqueue(mutation(suggestion), TransferState.PENDING)
            true
        }
        if (queued) afterCommit(wrote)
        return queued
    }

    /** Whether [captureId] is cached and unclassified, as the Inbox decides it, read from that Capture's anchors alone. */
    private fun unclassified(captureId: String): Boolean {
        if (db.cache().get(CAPTURE, captureId) == null) return false
        val attachments = db.cache().holding(ATTACHMENT, captureId)
            .map { wireJson.decodeFromString(Attachment.serializer(), it.data) }
            .filter { it.captureId == captureId }
        return Inbox.anchors(captureId, attachments).none(db.outbox()::reaches)
    }

    private class Layers(
        val inbox: Inbox,
        val suggestions: Map<String, CachedEntity>,
        val snapshots: Map<String, Snapshot>,
        val extractions: Map<String, Excerpts.Extraction>,
        val last: Map<String, ReviewLayer>,
        val captures: Set<String>,
        val captureSeqs: Map<String, Long>,
    )

    private fun read(layers: List<ReviewLayer>): Layers {
        val cached = layers.filter { it.state == null }
        val (artifacts, rows) = cached
            .map { CachedEntity(EntityName(it.entity), it.id, it.rev, wireJson.parseToJsonElement(it.json).jsonObject) }
            .partition { it.entity == EntityName.ARTIFACT }
        val queued = layers.filter { it.state != null && it.entity == RELATION }
            .mapNotNull { layer -> (wireJson.decodeFromString(MutationSerializer, layer.json) as? CreateRelation)?.let { layer.seq to it } }
        val made = queued.map { (_, create) ->
            val relation = Relation(create.id, create.data.from, create.data.type, create.data.to)
            CachedEntity(EntityName.RELATION, create.id, 0, wireJson.encodeToJsonElement(Relation.serializer(), relation).jsonObject)
        }
        val captureSeqs = HashMap<String, Long>()
        for ((seq, create) in queued) {
            if (!create.data.to.startsWith(CAPTURE_REF)) continue
            captureSeqs.merge(create.data.to.removePrefix(CAPTURE_REF), seq) { a, b -> maxOf(a, b) }
        }
        val last = HashMap<String, ReviewLayer>()
        for (layer in layers) {
            if (layer.state == null || layer.entity != SUGGESTION) continue
            if ((last[layer.id]?.seq ?: Long.MIN_VALUE) < layer.seq) last[layer.id] = layer
        }
        return Layers(
            inbox = Inbox.of(rows + made),
            suggestions = rows.filter { it.entity == EntityName.SUGGESTION }.associateBy { it.id },
            snapshots = snapshotsOf(artifacts.map { it.data }),
            extractions = extractionsOf(artifacts.map { it.data }),
            last = last,
            captures = rows.filter { it.entity == EntityName.CAPTURE }.mapTo(HashSet()) { it.id },
            captureSeqs = captureSeqs,
        )
    }

    /**
     * Reads, by id, the Items the shown cards need besides [layers]: the one each patch shown, open or decided here,
     * changes, and the one each accept of this device made.
     */
    private fun shownOf(layers: List<ReviewLayer>, whole: Boolean): Shown {
        val read = read(layers)
        val decoded = HashMap<String, Suggestion?>()
        read.inbox.suggestions.associateByTo(decoded) { it.id }
        fun suggestion(id: String): Suggestion? =
            decoded.getOrPut(id) { read.suggestions[id]?.let { wireJson.decodeFromJsonElement(Suggestion.serializer(), it.data) } }

        val open = read.inbox.suggestions.mapTo(HashSet()) { it.id }
        val decided = read.last.values.sortedByDescending { it.seq }.asSequence()
            .filter { it.id !in open && it.state != TransferState.REJECTED.column }
            .mapNotNull { suggestion(it.id) }
            .take(Inbox.ROWS)
            .toList()
        val patched = (read.inbox.suggestions + decided).mapNotNull { (it.proposal() as? Proposal.ItemPatch)?.id }
        val made = read.last.keys.mapNotNull { id -> suggestion(id)?.takeIf { it.state == SuggestionState.ACCEPTED }?.createdItemId }
        val items = (patched + made).distinct().chunked(IDS_PER_QUERY)
            .flatMap { ids -> db.cache().rowsIn(ITEM, ids) }
            .associate { it.id to wireJson.parseToJsonElement(it.data).jsonObject }

        val carries = (read.inbox.suggestions + decided).mapNotNull { suggestion ->
            (suggestion.proposal() as? Proposal.InkCarry)?.let { suggestion.id to carryOf(it) }
        }.toMap()

        fun sending(id: String): Boolean = read.last[id]?.state in SENDING

        fun accepted(id: String): Boolean =
            suggestion(id)?.state == SuggestionState.ACCEPTED || (sending(id) && read.last[id]?.let(::isAccept) == true)

        fun card(suggestion: Suggestion): Card {
            val last = read.last[suggestion.id]
            val patch = suggestion.proposal() as? Proposal.ItemPatch
            return Card(
                suggestion = suggestion,
                decision = decisionOf(suggestion, last?.state, last?.result, last?.json) { id -> items[id]?.let(::madeItem) },
                pairAccepted = suggestion.conflictsWith.orEmpty().any(::accepted),
                form = AcceptForm.of(suggestion, zone, patch?.let { items[it.id] }),
                snapshots = suggestion.locators().mapNotNull(Excerpts::pageOf)
                    .mapNotNull { blob -> read.snapshots[blob]?.let { blob to it } }
                    .toMap(),
                extractions = suggestion.locators().mapNotNull(Excerpts::pageOf)
                    .mapNotNull { blob -> read.extractions[blob]?.let { blob to it } }
                    .toMap(),
                patchedTitle = patch?.let { items[it.id] }?.get("title")?.jsonPrimitive?.content,
                carry = carries[suggestion.id],
            )
        }

        val cards = HashMap<String, Card?>()
        fun shown(suggestion: Suggestion): Card = card(suggestion).also { cards[suggestion.id] = it }
        return Shown(
            cards = read.inbox.suggestions.map(::shown),
            captures = read.inbox.captures,
            decided = decided.map(::shown),
            seqs = read.last.mapValues { it.value.seq } + read.captureSeqs,
            held = read.captures,
            whole = whole,
            cardOf = { id -> cards.getOrPut(id) { suggestion(id)?.let(::card) } },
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

    /** [body] is the last Mutation of the Suggestion, [state] and [result] where it stands. */
    private fun decisionOf(suggestion: Suggestion, state: String?, result: String?, body: String?, item: (String) -> MadeItem?): Decision = when {
        state in SENDING -> Decision.Sending
        suggestion.state == SuggestionState.ACCEPTED -> Decision.Accepted(suggestion.createdItemId?.let(item))
        suggestion.state == SuggestionState.DISMISSED -> Decision.Dismissed
        suggestion.state == SuggestionState.SUPERSEDED -> Decision.Superseded
        state == TransferState.REJECTED.column -> Decision.Refused(
            result?.let { wireJson.decodeFromString(MutationResult.serializer(), it).decided().reason },
            edited = body?.let { wireJson.decodeFromString(MutationSerializer, it) as? AcceptSuggestion }?.edits != null,
        )
        result != null && lostState(wireJson.decodeFromString(MutationResult.serializer(), result).decided()) -> Decision.Sending
        else -> Decision.Open
    }

    /**
     * A conflict means the Hub decided the Suggestion, before (a conflict on state) or by this accept, whose patch lost
     * every key it set and is recorded accepted all the same: still open in the cache, it waits for the pull.
     */
    private fun lostState(result: MutationResult): Boolean = result.result == MutationOutcome.CONFLICT

    private fun isAccept(layer: ReviewLayer): Boolean = wireJson.decodeFromString(MutationSerializer, layer.json) is AcceptSuggestion

    private fun madeItem(row: JsonObject): MadeItem =
        MadeItem(row.getValue("title").jsonPrimitive.content, ItemKind(row.getValue("kind").jsonPrimitive.content))

    companion object {
        private const val SUGGESTION = "suggestion"
        private const val RELATION = "relation"
        private const val ITEM = "item"
        private const val CAPTURE = "capture"
        private const val CAPTURE_REF = "capture:"
        private const val ATTACHMENT = "attachment"

        /** Under SQLite's least limit of bound variables, 999. */
        private const val IDS_PER_QUERY = 500

        /** The kinds an unclassified Capture is made into (decision 5), in the order a screen offers them. */
        val MADE_KINDS: Set<ItemKind> = setOf(
            ItemKind.ANNOUNCEMENT,
            ItemKind.COURSE,
            ItemKind.EVENT,
            ItemKind.NOTE,
            ItemKind.OPPORTUNITY,
            ItemKind.ORGANIZATION,
        )

        private val SENDING = setOf(
            TransferState.HELD.column,
            TransferState.PENDING.column,
            TransferState.ACKED.column,
            TransferState.PULLING.column,
        )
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
