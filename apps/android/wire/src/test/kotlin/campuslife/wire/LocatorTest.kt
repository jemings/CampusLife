package campuslife.wire

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class LocatorTest {
    private fun locator(text: String): JsonObject = wireJson.parseToJsonElement(text).jsonObject

    @Test
    fun `an unknown kind keeps its blob when it has one`() {
        val read = Locator.read(locator("""{"v": 2, "kind": "annotation", "blob": "$SHA", "layer": "pencil"}"""))

        assertEquals(SHA, read.blob)
    }

    @Test
    fun `an unknown kind without a blob has none`() {
        assertNull(Locator.read(locator("""{"v": 1, "kind": "hologram"}""")).blob)
    }

    @Test
    fun `a media_time is anchored to its Capture or to its Blob`() {
        val onCapture = Locator.read(locator("""{"v": 1, "kind": "media_time", "capture": "$REC", "start_ms": 0, "end_ms": 1}"""))
        val onBlob = Locator.read(locator("""{"v": 1, "kind": "media_time", "blob": "$SHA", "start_ms": 0, "end_ms": 1}"""))

        assertEquals(MediaAnchor.Capture(REC), (onCapture as Locator.MediaTime).anchor)
        assertNull(onCapture.blob)
        assertEquals(MediaAnchor.Blob(SHA), (onBlob as Locator.MediaTime).anchor)
        assertEquals(SHA, onBlob.blob)
    }

    @Test
    fun `a media_time with both anchors or with neither does not read`() {
        for (anchors in listOf(""""capture": "$REC", "blob": "$SHA",""", "")) {
            val text = """{"v": 1, "kind": "media_time", $anchors "start_ms": 0, "end_ms": 1}"""
            assertThrows(text, IllegalArgumentException::class.java) { Locator.read(locator(text)) }
        }
    }

    private companion object {
        const val SHA = "1111111111111111111111111111111111111111111111111111111111111111"
        const val REC = "00000000-0000-4000-8000-00000000c0de"
    }
}
