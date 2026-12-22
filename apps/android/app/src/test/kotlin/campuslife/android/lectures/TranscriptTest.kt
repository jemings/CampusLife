package campuslife.android.lectures

import campuslife.wire.ArtifactBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which times the lines of a transcript have, and which is heard, as the iPad has them (D37). */
class TranscriptTest {
    private val heard = "a".repeat(64)
    private val other = "b".repeat(64)

    @Test
    fun `a line has the times of its own file, and none of another`() {
        val lines = lines(
            block("하나", time(heard, 1_000, 2_000), time(heard, 5_000, 6_000)),
            block("둘", time(other, 3_000, 4_000)),
            block("셋"),
            block("넷", time(heard, 9_000, 8_000)),
        )

        assertEquals(listOf("하나", "둘", "셋", "넷"), lines.map { it.text })
        assertEquals(listOf(listOf(1_000L..2_000L, 5_000L..6_000L), emptyList(), emptyList(), emptyList()), lines.map { it.spans })
        assertEquals(listOf(1_000L, null, null, null), lines.map { it.startMs })
    }

    @Test
    fun `the line heard is the first whose span has the time, its end not its own`() {
        val lines = lines(block("하나", time(heard, 1_000, 2_000)), block("둘", time(heard, 2_000, 3_000)), block("순간", time(heard, 4_000, 4_000)))

        assertEquals(listOf(null, 0, 0, 1, null, 2, null), listOf(999L, 1_000L, 1_999L, 2_000L, 3_000L, 4_000L, 4_001L).map(lines::at))
        assertEquals(listOf(0, 0, 1, 1, 2), listOf(0L, 1_500L, 2_500L, 3_500L, 9_000L).map(lines::nearest))
        assertNull(emptyList<TranscriptLine>().at(0))
    }

    private fun lines(vararg blocks: String) =
        ArtifactBody.read("""{"blocks":[${blocks.joinToString(",")}],"v":1,"warnings":[]}""".byteInputStream()).transcript(heard)

    private fun block(text: String, vararg refs: String) = """{"id":"$text","block_type":"segment","text":"$text","refs":[${refs.joinToString(",")}]}"""

    private fun time(blob: String, from: Long, to: Long) =
        """{"v":1,"kind":"media_time","blob":"$blob","start_ms":$from,"end_ms":$to}"""
}
