package campuslife.wire

import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MaterialTest {
    private val slides = Attachment(
        id = "00000000-0000-4000-8000-000000000021",
        captureId = "00000000-0000-4000-8000-000000000011",
        blobSha256 = ORIGINAL,
        role = AttachmentRole.FILE,
        detectedMime = "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        cloudPolicy = CloudPolicy.LOCAL_ONLY,
    )

    private fun json(text: String): JsonObject = wireJson.parseToJsonElement(text).jsonObject

    private fun rendition(id: String, content: String, createdAt: String): JsonObject = json(
        """{"id": "$id", "artifact_type": "rendition", "subject_ref": "blob:$ORIGINAL", "job_key": "${"33".repeat(32)}",
           "pipeline_version": "libreoffice-1_24.2", "input_hashes": ["$ORIGINAL"], "content_blob": "$content",
           "created_at": "$createdAt"}""",
    )

    @Test
    fun `a rendition opens as the current rendition Artifact, read typed`() {
        val opened = Material.of(
            slides,
            listOf(
                rendition(FIRST, "44".repeat(32), "2026-03-02T01:00:00.000Z"),
                rendition(SECOND, "45".repeat(32), "2026-03-02T00:59:59.999Z"),
            ),
            emptyList(),
        )

        val artifact = (opened as Material.Rendition).artifact
        assertEquals(FIRST, artifact.id)
        assertEquals(ArtifactType.RENDITION, artifact.artifactType)
        assertEquals("libreoffice-1_24.2", artifact.pipelineVersion)
        assertEquals(Instant.parse("2026-03-02T01:00:00Z"), artifact.createdAt)
        assertEquals("44".repeat(32), opened.blob)
    }

    @Test
    fun `an Artifact of a type this build does not know reads, and keeps its type`() {
        val read = Artifact.read(
            json(
                """{"id": "$FIRST", "artifact_type": "hologram", "subject_ref": "blob:$ORIGINAL", "job_key": "${"33".repeat(32)}",
                   "pipeline_version": "1", "input_hashes": [], "content_blob": "${"44".repeat(32)}",
                   "created_at": "2026-03-02T01:00:00.000Z", "glow": true}""",
            ),
        )

        assertEquals(ArtifactType("hologram"), read.artifactType)
    }

    @Test
    fun `a current rendition the Hub wrote without its content Blob does not read`() {
        val broken = JsonObject(rendition(FIRST, "44".repeat(32), "2026-03-02T01:00:00.000Z") - "content_blob")

        assertThrows(IllegalArgumentException::class.java) { Material.of(slides, listOf(broken), emptyList()) }
    }

    private companion object {
        val ORIGINAL = "11".repeat(32)
        const val FIRST = "00000000-0000-4000-8000-000000000001"
        const val SECOND = "00000000-0000-4000-8000-000000000002"
    }
}
