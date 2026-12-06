package campuslife.wire

import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertThrows
import org.junit.Test

/** The fixed forms of the wire's times: a time in another form is a serialization error, which every reader skips. */
class ScalarsTest {
    @Test
    fun `an Artifact whose time is in another form is not an Artifact, as Artifact read says`() {
        val json = wireJson.parseToJsonElement(
            """{"id": "00000000-0000-4000-8000-000000000031", "artifact_type": "rendition", "subject_ref": "blob:${"11".repeat(32)}",
               "job_key": "${"33".repeat(32)}", "pipeline_version": "libreoffice-1_24.2", "input_hashes": ["${"11".repeat(32)}"],
               "content_blob": "${"31".repeat(32)}", "created_at": "2026-03-02T01:00:00Z"}""",
        ).jsonObject

        assertThrows(IllegalArgumentException::class.java) { Artifact.read(json) }
    }
}
