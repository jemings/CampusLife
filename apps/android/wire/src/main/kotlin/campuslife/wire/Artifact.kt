@file:UseSerializers(InstantSerializer::class)

package campuslife.wire

import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.JsonObject

/**
 * artifact/artifact: an immutable derived result (D9), all of it written by the Hub. The app keeps Artifacts as the JSON
 * the Hub sent and reads one here when it acts on it, as [Material.of] reads the rendition it opens (#76).
 */
@Serializable
data class Artifact(
    val id: String,
    @SerialName("artifact_type") val artifactType: ArtifactType,
    @SerialName("subject_ref") val subjectRef: String,
    @SerialName("job_key") val jobKey: String,
    val provider: String? = null,
    val model: String? = null,
    @SerialName("prompt_version") val promptVersion: String? = null,
    @SerialName("pipeline_version") val pipelineVersion: String,
    @SerialName("input_hashes") val inputHashes: List<String>,
    /** The body: for a rendition the PDF itself, for a web_snapshot the page as fetched. */
    @SerialName("content_blob") val contentBlob: String,
    @SerialName("created_at") val createdAt: Instant,
    val fetched: Fetched? = null,
) {
    /** What a web_snapshot fetch ended at: the URL after redirects and the media type without parameters. */
    @Serializable
    data class Fetched(
        @SerialName("final_url") val finalUrl: String,
        @SerialName("media_type") val mediaType: String,
    )

    companion object {
        /** Throws an IllegalArgumentException when [json] is not an Artifact. */
        fun read(json: JsonObject): Artifact = wireJson.decodeFromJsonElement(serializer(), json)
    }
}
