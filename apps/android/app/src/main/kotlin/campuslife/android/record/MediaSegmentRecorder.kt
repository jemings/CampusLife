package campuslife.android.record

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import java.io.File
import java.io.IOException
import java.time.Duration

/**
 * [SegmentRecorder] over MediaRecorder.setNextOutputFile (D15 (a)): AAC in MPEG-4, so each segment is audio/mp4. It
 * rotates by size, so [SEGMENT_BYTES] keeps each segment within five minutes. Whether a file is complete when the next
 * one is reported started is for #53 to find on a device (O3), and so is what a file open when the process died holds:
 * until then such a file is sealed as it is unless it is empty.
 */
class MediaSegmentRecorder(
    private val context: Context,
    /** Makes the MediaRecorder each recording runs on. */
    private val newRecorder: (Context) -> MediaRecorder = ::MediaRecorder,
) : SegmentRecorder {
    private var recorder: MediaRecorder? = null
    private var listener: SegmentRecorder.Listener? = null
    private var current: File? = null
    private var coming: File? = null

    override fun start(first: File, next: () -> File, listener: SegmentRecorder.Listener) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO is not granted")
        }
        val media = newRecorder(context)
        try {
            media.setAudioSource(MediaRecorder.AudioSource.MIC)
            media.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            media.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            media.setAudioChannels(1)
            media.setAudioSamplingRate(SAMPLE_RATE)
            media.setAudioEncodingBitRate(BIT_RATE)
            media.setMaxFileSize(SEGMENT_BYTES)
            media.setOutputFile(first)
            media.setOnInfoListener { _, what, _ -> info(what, next) }
            media.setOnErrorListener { _, what, extra -> failed(IOException("MediaRecorder error $what ($extra)")) }
            media.prepare()
            media.start()
        } catch (failure: Exception) {
            media.release()
            throw failure
        }
        recorder = media
        this.listener = listener
        current = first
        listener.onSegmentOpened(first)
    }

    override fun pause() {
        recorder?.pause()
    }

    override fun resume() {
        recorder?.resume()
    }

    override fun stop() {
        val media = recorder ?: return
        val last = current
        val told = listener
        try {
            media.stop()
        } catch (_: RuntimeException) {
            // MediaRecorder.stop throws when no audio came before it, and its documentation says to delete the file. It throws for
            // other reasons too, as when the disk is full, and then the file may be all there is of the last minutes: only one
            // that holds no sound goes.
            if (last != null && !holdsRecorded(last)) last.delete()
        } finally {
            release()
        }
        last?.let { told?.onSegmentClosed(it) }
    }

    private fun info(what: Int, next: () -> File) {
        val media = recorder ?: return
        when (what) {
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING -> {
                val file = next()
                coming = file
                media.setNextOutputFile(file)
            }
            MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> {
                current?.let { listener?.onSegmentClosed(it) }
                current = coming
                coming = null
                current?.let { listener?.onSegmentOpened(it) }
            }
            // No next file was taken in time, and MediaRecorder has stopped.
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED -> failed(IOException("a segment filled before the next one opened"))
        }
    }

    private fun failed(cause: Throwable) {
        val told = listener
        release()
        told?.onError(cause)
    }

    private fun release() {
        recorder?.release()
        recorder = null
        listener = null
        current = null
        coming = null
    }

    companion object {
        /** AAC at 64 kbit/s mono: speech in a lecture room, about 29 MB an hour. */
        const val BIT_RATE = 64_000
        const val SAMPLE_RATE = 44_100

        /** Five minutes at [BIT_RATE]; MediaRecorder rotates by size, so this bounds each segment's length (decision 13). */
        val SEGMENT_BYTES: Long = segmentBytes(BIT_RATE, Duration.ofMinutes(5))

        /** The size a segment rotates at so that it holds at most [longest] at [bitRate] bits per second. */
        fun segmentBytes(bitRate: Int, longest: Duration): Long = bitRate.toLong() / 8 * longest.seconds
    }
}
