package campuslife.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * annotation_layer/annotation_layer: what one Device wrote by hand on one page of a PDF Blob (D12, #17). Its revision is
 * the pair [drawingBlob] and [strokesBlob], named by the strokes. Pages count from 1.
 */
@Serializable
data class AnnotationLayer(
    val id: String,
    @SerialName("target_blob_sha256") val targetBlobSha256: String,
    @SerialName("page_number") val pageNumber: Long,
    @SerialName("author_device_id") val authorDeviceId: String,
    val rev: Long,
    @SerialName("drawing_blob") val drawingBlob: String,
    @SerialName("strokes_blob") val strokesBlob: String,
    /** False once everything was erased: such a layer does not hold its rendition open ([Material.of]). */
    @SerialName("has_ink") val hasInk: Boolean,
    /** The layer this one is a sibling of, until the user resolves the two: a drawn one that is no sibling itself. */
    @SerialName("conflict_of") val conflictOf: String? = null,
    /** The copy that goes on in this layer's place; this one is no longer drawn. */
    @SerialName("adopted_by") val adoptedBy: String? = null,
)

/** The columns of a layer a client writes in layer.save. */
@Serializable
data class LayerRevision(
    val id: String,
    @SerialName("target_blob_sha256") val targetBlobSha256: String,
    @SerialName("page_number") val pageNumber: Long,
    @SerialName("drawing_blob") val drawingBlob: String,
    @SerialName("strokes_blob") val strokesBlob: String,
)
