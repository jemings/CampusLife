package campuslife.wire

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Of the Artifacts of [artifactType] about [subjectRef], the one whose (created_at, id) is greatest; null when there is
 * none (#8 decision 4; HARNESS "current vector"). The app keeps Artifacts as the JSON the Hub sent, so this reads that
 * JSON. A purged Artifact is not among them: its tombstone removed it. created_at has one fixed form and an id is
 * lowercase hex, so both order as text.
 */
fun currentArtifact(artifacts: List<JsonObject>, subjectRef: String, artifactType: String): JsonObject? =
    artifacts
        .filter { it.text("subject_ref") == subjectRef && it.text("artifact_type") == artifactType }
        .maxWithOrNull(compareBy<JsonObject>({ it.text("created_at") }, { it.text("id") }))

internal fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
