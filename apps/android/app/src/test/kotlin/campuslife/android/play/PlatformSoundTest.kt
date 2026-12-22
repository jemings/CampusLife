package campuslife.android.play

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.lectures.Stop
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowMediaPlayer

/** The platform's player and its sound, behind the seams the app plays through. */
@RunWith(AndroidJUnit4::class)
class PlatformSoundTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val audio = app.getSystemService(AudioManager::class.java)
    private val told = mutableListOf<String>()
    private val events = object : SoundEvents {
        override fun onEnd() {
            told += "end"
        }

        override fun onFailed() {
            told += "failed"
        }

        override fun onDied() {
            told += "died"
        }
    }

    @After
    fun forget() = ShadowMediaPlayer.resetStaticState()

    @Test
    fun `it plays from where it is put, and tells of its end`() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(10_000, 0) }
        val sound = PlatformSound.open(folder.newFile(), events)
        assertEquals(10_000L, sound.lengthMs)

        sound.seek(9_000)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(9_000L, sound.atMs)
        sound.play()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))

        assertEquals(listOf("end"), told)
        sound.close()
    }

    @Test
    fun `a file that is gone is told apart from one that is no sound`() {
        ShadowMediaPlayer.setMediaInfoProvider { throw IOException("no sound") }

        assertThrows(FileNotFoundException::class.java) { PlatformSound.open(File(folder.root, "gone"), events) }
        val unread = assertThrows(IOException::class.java) { PlatformSound.open(folder.newFile(), events) }
        assertFalse(unread is FileNotFoundException)
    }

    @Test
    fun `a player that died under it is told apart from a file that does not play`() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(10_000, 0) }
        var platform: ShadowMediaPlayer? = null
        ShadowMediaPlayer.setCreateListener { _, shadow -> platform = shadow }
        PlatformSound.open(folder.newFile(), events)

        platform!!.invokeErrorListener(MediaPlayer.MEDIA_ERROR_SERVER_DIED, 0)
        platform!!.invokeErrorListener(MediaPlayer.MEDIA_ERROR_UNKNOWN, MediaPlayer.MEDIA_ERROR_MALFORMED)

        assertEquals(listOf("died", "failed"), told)
    }

    /** With no server behind it the platform answers 0, and throws nothing. */
    @Test
    fun `a player that died under it does not lose the place, and 0 is one where it was put`() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(10_000, 0) }
        var platform: ShadowMediaPlayer? = null
        ShadowMediaPlayer.setCreateListener { _, shadow -> platform = shadow }
        val sound = PlatformSound.open(folder.newFile(), events)
        assertEquals(0L, sound.atMs)
        platform!!.setCurrentPosition(4_000)
        assertEquals(4_000L, sound.atMs)

        platform!!.setCurrentPosition(0)
        assertEquals(4_000L, sound.atMs)

        sound.seek(0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0L, sound.atMs)
    }

    @Test
    fun `it is silent once another app has the sound, or the headphones come out, and not for a moment's notice`() {
        val lost = mutableListOf<Stop>()
        val focus = AndroidSoundFocus(app)

        assertTrue(focus.take { lost += it })
        val request = shadowOf(audio).lastAudioFocusRequest
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, request.durationHint)
        for (change in listOf(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, AudioManager.AUDIOFOCUS_GAIN, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS)) {
            request.listener.onAudioFocusChange(change)
        }
        noisy()
        assertEquals(listOf(Stop.OTHER_SOUND, Stop.OTHER_SOUND, Stop.HEADPHONES), lost)

        focus.give()
        noisy()
        assertEquals(3, lost.size)
        assertEquals(request.audioFocusRequest, shadowOf(audio).lastAbandonedAudioFocusRequest)
    }

    @Test
    fun `a sound the system does not give is not taken`() {
        shadowOf(audio).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)

        assertFalse(AndroidSoundFocus(app).take {})
    }

    private fun noisy() {
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
    }
}
