package campuslife.wire

import kotlinx.serialization.json.JsonObject

/**
 * What opens for an Attachment (#76 decision 1; HARNESS "material vector"): a Blob to show as a PDF, or why there is
 * none. Clients do not render Office or HWP files themselves; the Hub renders them to PDF (FILE-INGESTION §5).
 */
sealed interface Material {
    /** A Material that opens a PDF Blob. */
    sealed interface Opens : Material {
        val blob: String
    }

    /** The Attachment's own Blob: a PDF. */
    data class Original(override val blob: String) : Opens

    /** The rendition of the Attachment's Blob that opens. */
    data class Rendition(val artifact: Artifact) : Opens {
        override val blob: String get() = artifact.contentBlob
    }

    /** A type the Hub renders, whose rendition is not here (yet). Why is #8's processing_summary, not this. */
    data object NoRendition : Material

    /** A type nothing here or on the Hub shows as a PDF: the original can only be saved. */
    data object Unsupported : Material

    /** The Hub has not said what the bytes are yet. */
    data object Identifying : Material

    companion object {
        const val PDF = "application/pdf"

        /**
         * The detected types a Hub converter renders to PDF (D31): the harness holds this set to the contract's
         * fixtures/rendered_media_types, as the Python reference and the Swift client are held, and the Hub's tests hold
         * every render converter its default registry is given to the Python one.
         */
        val RENDERED_MEDIA_TYPES: Set<String> = setOf(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/msword",
            "application/vnd.ms-powerpoint",
            "application/vnd.ms-excel",
            "application/x-hwp",
            "application/hwp+zip",
        )

        /**
         * A PDF the Hub detected opens itself. Otherwise a rendition of the Attachment's Blob opens, whatever the type,
         * since a newer Hub may render more: the current one of those a drawn layer has ink on, or of all when none is
         * (#17 decision 14). [artifacts] and [layers] are the ones the app keeps, the Artifacts as the Hub sent them; an
         * app that keeps no layers passes none, and then handwriting does not hold its rendition open. Without a
         * rendition, an Attachment the Hub has not identified is [Identifying] (a declared type is the sender's word,
         * not the bytes), one of a type the Hub renders has [NoRendition], and any other is [Unsupported].
         * Throws an IllegalArgumentException when the rendition that opens is not an Artifact.
         */
        fun of(attachment: Attachment, artifacts: List<JsonObject>, layers: List<AnnotationLayer>): Material {
            val detected = attachment.detectedMime
            if (detected == PDF) return Original(attachment.blobSha256)
            renditionToOpen(artifacts, layers, "blob:${attachment.blobSha256}")?.let { return Rendition(Artifact.read(it)) }
            return when (detected) {
                null -> Identifying
                in RENDERED_MEDIA_TYPES -> NoRendition
                else -> Unsupported
            }
        }

        private fun renditionToOpen(artifacts: List<JsonObject>, layers: List<AnnotationLayer>, subjectRef: String): JsonObject? {
            val writtenOn = layers.filter { it.hasInk && it.adoptedBy == null }.map { it.targetBlobSha256 }.toSet()
            val withInk = artifacts.filter { it.text("content_blob") in writtenOn }
            return currentArtifact(withInk, subjectRef, ArtifactType.RENDITION.value)
                ?: currentArtifact(artifacts, subjectRef, ArtifactType.RENDITION.value)
        }
    }
}
