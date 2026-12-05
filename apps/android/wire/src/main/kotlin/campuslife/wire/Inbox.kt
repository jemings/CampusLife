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
            val read = rows.filter { it.entity in READ }.sortedByDescending { it.rev }.map { FeedRow.read(it.entity, it.data) }
            val related = read.filterIsInstance<FeedRow.OfRelation>()
                .flatMapTo(HashSet()) { listOf(it.relation.from, it.relation.to) }
            val attachments = read.filterIsInstance<FeedRow.OfAttachment>()
                .groupBy({ it.attachment.captureId }, { it.attachment })
            return Inbox(
                suggestions = read.filterIsInstance<FeedRow.OfSuggestion>()
                    .map { it.suggestion }
                    .filter { it.state == SuggestionState.OPEN },
                captures = read.filterIsInstance<FeedRow.OfCapture>()
                    .map { it.capture }
                    .filter { capture -> anchors(capture, attachments[capture.id].orEmpty()).none(related::contains) },
            )
        }

        private val READ = setOf(EntityName.SUGGESTION, EntityName.CAPTURE, EntityName.ATTACHMENT, EntityName.RELATION)

        private fun anchors(capture: Capture, attachments: List<Attachment>): List<String> =
            listOf("capture:${capture.id}") +
                attachments.flatMap { listOf("attachment:${it.id}", "blob:${it.blobSha256}") }
    }
}
