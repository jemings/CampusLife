package campuslife.android.record

import android.content.Context
import java.io.File
import java.time.Duration

/** [SegmentRecorder] over MediaRecorder.setNextOutputFile (D15 (a)); AAC in MPEG-4, so each segment is audio/mp4. */
class MediaSegmentRecorder(private val context: Context) : SegmentRecorder {
    override fun start(first: File, next: () -> File, listener: SegmentRecorder.Listener): Unit = TODO()

    override fun pause(): Unit = TODO()

    override fun resume(): Unit = TODO()

    override fun stop(): Unit = TODO()

    companion object {
        /** AAC at 64 kbit/s mono: speech in a lecture room, about 29 MB an hour. */
        const val BIT_RATE = 64_000

        /** Five minutes at [BIT_RATE]; MediaRecorder rotates by size, so this bounds each segment's length (decision 13). */
        val SEGMENT_BYTES: Long get() = TODO()

        /** The size a segment rotates at so that it holds at most [longest] at [bitRate] bits per second. */
        fun segmentBytes(bitRate: Int, longest: Duration): Long = TODO()
    }
}
