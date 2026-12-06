package campuslife.wire

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** One entity_cache row: the data of the last changes row of (entity, id), and that row's rev. */
@Serializable
data class CachedEntity(val entity: EntityName, val id: String, val rev: Long, val data: JsonObject)

/**
 * The Inbox (#9 decision 1, DOMAIN-MODEL §4), computed from cached rows and never stored: the open Suggestions and
 * the unclassified Captures, each the last written first. A Capture is unclassified while no Relation has, at either
 * end, the Capture, one of its Attachments or one of their Blobs, whatever the Relation's type; a Relation that reaches
 * a Blob another Capture shares classifies both (D2). The contract's inbox vectors hold the rule the Hub keeps too.
 */
data class Inbox(val suggestions: List<Suggestion>, val captures: List<Capture>) {
    companion object {
        /** Of each part, the most a screen draws, as the Hub's review page does. */
        const val ROWS = 200

        fun of(rows: Iterable<CachedEntity>): Inbox {
            val read = rows.filter { it.entity in READ }.map { it.rev to FeedRow.read(it.entity, it.data) }
            val related = read.mapNotNull { (it.second as? FeedRow.OfRelation)?.relation }
                .flatMapTo(HashSet()) { listOf(it.from, it.to) }
            val attachments = read.mapNotNull { (it.second as? FeedRow.OfAttachment)?.attachment }
                .groupBy { it.captureId }
            return Inbox(
                suggestions = read.lastFirst { (it as? FeedRow.OfSuggestion)?.suggestion?.takeIf { it.state == SuggestionState.OPEN } },
                captures = read.lastFirst { row ->
                    (row as? FeedRow.OfCapture)?.capture
                        ?.takeIf { capture -> anchors(capture.id, attachments[capture.id].orEmpty()).none(related::contains) }
                },
            )
        }

        /**
         * What a Relation reaching classifies the Capture [captureId] with [attachments], its own: the Capture, each
         * Attachment and each of their Blobs, as Relation ends.
         */
        fun anchors(captureId: String, attachments: List<Attachment>): List<String> =
            listOf("capture:$captureId") + attachments.flatMap { listOf("attachment:${it.id}", "blob:${it.blobSha256}") }

        private val READ = setOf(EntityName.SUGGESTION, EntityName.CAPTURE, EntityName.ATTACHMENT, EntityName.RELATION)

        /** The rows [pick] keeps, the greatest rev first; only they are sorted. */
        private fun <T : Any> List<Pair<Long, FeedRow>>.lastFirst(pick: (FeedRow) -> T?): List<T> =
            mapNotNull { (rev, row) -> pick(row)?.let { rev to it } }.sortedByDescending { it.first }.map { it.second }
    }
}
