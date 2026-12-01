package campuslife.android.record

import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaSegmentRecorderTest {
    @Test
    fun `a segment rotates at the size five minutes take at the bit rate, so none holds more`() {
        assertEquals(2_400_000L, MediaSegmentRecorder.segmentBytes(64_000, Duration.ofMinutes(5)))
        assertEquals(MediaSegmentRecorder.SEGMENT_BYTES, MediaSegmentRecorder.segmentBytes(MediaSegmentRecorder.BIT_RATE, Duration.ofMinutes(5)))
    }
}
