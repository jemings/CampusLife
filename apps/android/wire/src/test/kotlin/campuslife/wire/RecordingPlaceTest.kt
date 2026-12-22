package campuslife.wire

import campuslife.wire.RecordingPlaces.TIMELINE
import campuslife.wire.RecordingPlaces.blob
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters

private object RecordingPlaces {
    private fun event(type: TimelineEventType, ms: Long) = TimelineEvent(type, 1_000_000_000_000 + ms * 1_000_000, ms)

    /** Three segments, opened at 0, 300 000 and 600 000 ms. */
    val TIMELINE = Timeline(
        bootId = "b",
        anchors = listOf(TimelineAnchor(wallMs = 1_772_411_400_000, monoNs = 1_000_000_000_000)),
        events = listOf(
            event(TimelineEventType.START, 0),
            event(TimelineEventType.SEGMENT_CLOSE, 300_000),
            event(TimelineEventType.SEGMENT_OPEN, 300_000),
            event(TimelineEventType.SEGMENT_CLOSE, 600_000),
            event(TimelineEventType.SEGMENT_OPEN, 600_000),
            event(TimelineEventType.STOP, 700_000),
            event(TimelineEventType.SEGMENT_CLOSE, 700_000),
        ),
    )

    /** The Blob of segment [seq]. */
    fun blob(seq: Long): String = "$seq".repeat(64)
}

private fun recording(timeline: Timeline?, vararg held: Long) = Recording(timeline, held.associateWith(::blob))

/**
 * [Recording.place] is the Hub's evidence._on_segment. The expected places are the Hub's own, computed by
 * packages/api-contracts timeline.segment_at with some segments purged: the 20 cases of the iPad's RecordingPlaceTests,
 * under its names.
 */
@RunWith(Parameterized::class)
class RecordingPlaceTest(
    private val name: String,
    private val ms: Long,
    private val timeline: Timeline?,
    private val held: List<Long>,
    private val expected: Pair<Long, Long>?,
) {
    @Test
    fun placesAsTheHubDoes() {
        val place = expected?.let { (seq, offsetMs) -> Jump.Media(blob(seq), offsetMs) }

        assertEquals(name, place, recording(timeline, *held.toLongArray()).place(ms))
    }

    companion object {
        private val ALL = listOf(0L to 100_000L, 1L to 0L, 1L to 150_000L, 2L to 50_000L)
        private val NOWHERE = listOf(null, null, null, null)

        @JvmStatic
        @Parameters(name = "{0}")
        fun hub(): List<Array<Any?>> = listOf(
            Triple("all held", TIMELINE to listOf(0L, 1L, 2L), ALL),
            Triple("seq1 purged", TIMELINE to listOf(0L, 2L), listOf(0L to 100_000L, null, null, 2L to 50_000L)),
            Triple("seq0 purged", TIMELINE to listOf(1L, 2L), listOf(null, 1L to 0L, 1L to 150_000L, 2L to 50_000L)),
            Triple("only seq2", TIMELINE to listOf(2L), listOf(null, null, null, 2L to 50_000L)),
            Triple("no timeline", null to listOf(0L, 1L), NOWHERE),
        ).flatMap { (name, recording, places) ->
            listOf(100_000L, 300_000L, 450_000L, 650_000L).zip(places) { ms, place ->
                arrayOf<Any?>("$name ms=$ms", ms, recording.first, recording.second, place)
            }
        }.also { check(it.size == 20) }
    }
}

class RecordingTest {
    @Test
    fun `a recording counts as many segments as its last seq held makes`() {
        assertNull("four held, three opened", recording(TIMELINE, 0, 1, 2, 3).place(100_000))
        assertNull("one held, three opened", recording(TIMELINE, 0).place(100_000))
        assertNull("no number of segments", recording(TIMELINE, 0, 1, 2, Long.MAX_VALUE).place(100_000))
    }

    @Test
    fun `a time before the recording or without a segment has no place`() {
        val all = recording(TIMELINE, 0, 1, 2)

        assertNull(all.place(-1))
        assertEquals(Jump.Media(blob(0), 0), all.place(0))
        assertNull(recording(TIMELINE).place(100_000))
    }

    @Test
    fun `the last millisecond of a segment is in it and the next one starts the next`() {
        val all = recording(TIMELINE, 0, 1, 2)

        assertEquals(Jump.Media(blob(0), 299_999), all.place(299_999))
        assertEquals(Jump.Media(blob(1), 0), all.place(300_000))
        assertEquals(Jump.Media(blob(1), 299_999), all.place(599_999))
        assertEquals(Jump.Media(blob(2), 0), all.place(600_000))
        assertEquals(Jump.Media(blob(2), 9_223_372_036_854_175_807), all.place(Long.MAX_VALUE))
    }

    @Test
    fun `a timeline whose segments go back places as the Hub does`() {
        // timeline.segment_at of starts 0, 600 000, 300 000: (0, 450 000) and (2, 300 000).
        val back = Timeline(
            bootId = "b",
            anchors = emptyList(),
            events = listOf(
                TimelineEvent(TimelineEventType.START, 0, 0),
                TimelineEvent(TimelineEventType.SEGMENT_OPEN, 1_000_000_000, 600_000),
                TimelineEvent(TimelineEventType.SEGMENT_OPEN, 2_000_000_000, 300_000),
            ),
        )

        assertEquals(Jump.Media(blob(0), 450_000), recording(back, 0, 1, 2).place(450_000))
        assertEquals(Jump.Media(blob(2), 300_000), recording(back, 0, 1, 2).place(600_000))
    }

    @Test
    fun `of two segments with the same seq the one with the greatest id is the recording's`() {
        val rows = listOf(segment(1, seq = 0, blob = blob(1)), segment(2, seq = 0, blob = blob(2)))

        for (listed in listOf(rows, rows.reversed())) {
            assertEquals(Recording(TIMELINE, mapOf(0L to blob(2))), Recording.of(capture, listed))
        }
    }

    @Test
    fun `a recording is of its own Capture's audio segments that have a seq`() {
        val rows = listOf(
            segment(1, seq = 0, blob = blob(1)),
            segment(2, seq = 1, blob = blob(2)).copy(captureId = id(12)),
            segment(3, seq = 2, blob = blob(3)).copy(role = AttachmentRole.FILE),
            segment(4, seq = null, blob = blob(4)),
        )

        assertEquals(Recording(TIMELINE, mapOf(0L to blob(1))), Recording.of(capture, rows))
        assertEquals(Recording(null, emptyMap()), Recording.of(capture.copy(timeline = null), emptyList()))
    }

    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private val capture = Capture(
        id = id(11),
        deviceId = id(1),
        createdAt = Instant.parse("2026-03-09T00:00:00Z"),
        origin = Origin(OriginType.RECORD),
        timeline = TIMELINE,
    )

    private fun segment(n: Int, seq: Long?, blob: String) = Attachment(
        id = id(20 + n),
        captureId = capture.id,
        blobSha256 = blob,
        role = AttachmentRole.AUDIO_SEGMENT,
        seq = seq,
        cloudPolicy = CloudPolicy.LOCAL_ONLY,
    )
}
