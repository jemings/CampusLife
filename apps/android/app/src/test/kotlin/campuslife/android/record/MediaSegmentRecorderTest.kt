package campuslife.android.record

import android.Manifest
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import java.io.File
import java.nio.ByteBuffer
import java.time.Duration
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowMediaRecorder

/** The recorder over MediaRecorder: how it sets MediaRecorder up, and what it reports as MediaRecorder reports. */
@RunWith(AndroidJUnit4::class)
class MediaSegmentRecorderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val made = mutableListOf<MediaRecorder>()
    private val heard = Heard()
    private var files = 0

    @Before
    fun grant() = shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

    @Test
    fun `a segment rotates at the size five minutes take at the bit rate, so none holds more`() {
        assertEquals(2_400_000L, MediaSegmentRecorder.segmentBytes(64_000, Duration.ofMinutes(5)))
        assertEquals(MediaSegmentRecorder.SEGMENT_BYTES, MediaSegmentRecorder.segmentBytes(MediaSegmentRecorder.BIT_RATE, Duration.ofMinutes(5)))
    }

    @Test
    fun `it records AAC in MPEG-4 from the microphone, and asks MediaRecorder to stop each file at the segment size`() {
        val recorder = MediaSegmentRecorder(app) { context -> MediaRecorder(context).also(made::add) }

        recorder.start(nextFile(), ::nextFile, heard)

        val media = shadowOf(made.single())
        assertEquals(MediaRecorder.AudioSource.MIC, media.audioSource)
        assertEquals(MediaRecorder.OutputFormat.MPEG_4, media.outputFormat)
        assertEquals(MediaRecorder.AudioEncoder.AAC, media.audioEncoder)
        assertEquals(1, media.audioChannels)
        assertEquals(MediaSegmentRecorder.SAMPLE_RATE, media.audioSamplingRate)
        assertEquals(MediaSegmentRecorder.BIT_RATE, media.audioEncodingBitRate)
        assertEquals(MediaSegmentRecorder.SEGMENT_BYTES, media.maxFileSize)
        assertEquals(ShadowMediaRecorder.STATE_RECORDING, media.state)
        assertEquals(listOf("open seg-0"), heard.said)
    }

    @Test
    fun `as a file nears its size the next one is given, and as it starts the one before closes`() {
        val given = mutableListOf<File>()
        val recorder = MediaSegmentRecorder(app) { context ->
            object : MediaRecorder(context) {
                override fun setNextOutputFile(file: File) {
                    given += file
                }
            }.also(made::add)
        }
        recorder.start(nextFile(), ::nextFile, heard)
        val media = made.single()
        val info = shadowOf(media).infoListener

        info.onInfo(media, MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING, 0)
        assertEquals(listOf(File(folder.root, "seg-1")), given)
        assertEquals(listOf("open seg-0"), heard.said)
        info.onInfo(media, MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED, 0)
        recorder.stop()

        assertEquals(listOf("open seg-0", "close seg-0", "open seg-1", "close seg-1"), heard.said)
        assertEquals(ShadowMediaRecorder.STATE_RELEASED, shadowOf(media).state)
    }

    @Test
    fun `a file that fills before the next one is given ends the recording with an error`() {
        val recorder = MediaSegmentRecorder(app) { context -> MediaRecorder(context).also(made::add) }
        recorder.start(nextFile(), ::nextFile, heard)
        val media = made.single()

        shadowOf(media).infoListener.onInfo(media, MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED, 0)

        assertEquals(listOf("open seg-0", "error"), heard.said)
        assertEquals(ShadowMediaRecorder.STATE_RELEASED, shadowOf(media).state)
    }

    @Test
    fun `a file stopped before any audio came is deleted, and one that holds sound though it was not finished is kept`() {
        val recorder = MediaSegmentRecorder(app) { context ->
            object : MediaRecorder(context) {
                override fun stop() {
                    throw RuntimeException("stop failed: no audio was received")
                }
            }
        }
        val silent = nextFile()
        recorder.start(silent, ::nextFile, heard)
        silent.writeBytes(HEADER)
        recorder.stop()

        assertFalse(silent.exists())

        val cut = nextFile()
        recorder.start(cut, ::nextFile, heard)
        cut.writeBytes(HEADER + SOUND)
        recorder.stop()

        assertArrayEquals(HEADER + SOUND, cut.readBytes())
        assertEquals(listOf("open seg-0", "close seg-0", "open seg-1", "close seg-1"), heard.said)
    }

    @Test
    fun `the microphone is let go though the file cannot be judged, and the file stays`() {
        val recorder = MediaSegmentRecorder(app) { context ->
            object : MediaRecorder(context) {
                override fun stop() {
                    throw RuntimeException("stop failed")
                }
            }.also(made::add)
        }
        val file = nextFile()
        recorder.start(file, ::nextFile, heard)
        // A file that opens and cannot be read any further.
        file.writeBytes(UNREADABLE)

        recorder.stop()

        assertEquals(ShadowMediaRecorder.STATE_RELEASED, shadowOf(made.single()).state)
        assertTrue(file.exists())
        assertEquals(listOf("open seg-0", "close seg-0"), heard.said)
    }

    private fun nextFile(): File = File(folder.root, "seg-${files++}")

    private class Heard : SegmentRecorder.Listener {
        val said = mutableListOf<String>()

        override fun onSegmentOpened(file: File) {
            said += "open ${file.name}"
        }

        override fun onSegmentClosed(file: File) {
            said += "close ${file.name}"
        }

        override fun onError(cause: Throwable) {
            said += "error"
        }
    }

    private companion object {
        /** What a recorder writes before any sound: whose file it is, and a box that will hold the sound, its size not known yet. */
        val HEADER = byteArrayOf(0, 0, 0, 12) + "ftypmp42".toByteArray() + "????mdat".toByteArray()
        val SOUND = byteArrayOf(1, 2, 3)

        /** A box so long that the place after it is none a file has. */
        val UNREADABLE = byteArrayOf(0, 0, 0, 12) + "ftypmp42".toByteArray() +
            ByteBuffer.allocate(16).putInt(1).put("free".toByteArray()).putLong(Long.MAX_VALUE).array()
    }
}
