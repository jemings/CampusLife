package campuslife.wire

import java.time.Instant
import kotlinx.serialization.json.JsonObject

/** What a web_snapshot Artifact says of its fetch (artifact/artifact.json fetched and created_at), as a card shows it. */
data class Snapshot(val finalUrl: String, val mediaType: String, val fetchedAt: Instant)

/**
 * Of the web_snapshot Artifacts among [artifacts], kept as the JSON the Hub sent, what each content Blob was fetched as,
 * by sha256: the Blob a web_snapshot Locator anchors (D13). Of two Artifacts of one Blob, the one whose (created_at, id)
 * is greatest tells, as [currentArtifact] picks.
 */
fun snapshotsOf(artifacts: List<JsonObject>): Map<String, Snapshot> =
    artifacts
        .filter { it.text("artifact_type") == WEB_SNAPSHOT }
        .groupBy { it.text("content_blob") }
        .mapNotNull { (blob, of) ->
            val current = of.maxWith(compareBy<JsonObject>({ it.text("created_at") }, { it.text("id") }))
            val fetched = current["fetched"] as? JsonObject ?: return@mapNotNull null
            val finalUrl = fetched.text("final_url") ?: return@mapNotNull null
            val mediaType = fetched.text("media_type") ?: return@mapNotNull null
            val createdAt = current.text("created_at") ?: return@mapNotNull null
            blob?.let { it to Snapshot(finalUrl, mediaType, Instant.parse(createdAt)) }
        }
        .toMap()

/** The artifact_type of a web_snapshot Artifact. */
const val WEB_SNAPSHOT = "web_snapshot"
