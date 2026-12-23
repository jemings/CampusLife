package campuslife.android.play

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The one player as two destinations play in turn (#236 decision 10). */
@RunWith(AndroidJUnit4::class)
class SharedPlayerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val sounds = Sounds()
    private val recording = MutableStateFlow(false)
    private val uncaught = ConcurrentLinkedQueue<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, thrown -> uncaught += thrown })

    /** Held shut, it keeps the file [SLOW] from being opened. */
    private val gate = CountDownLatch(1)
    private val player = Player(
        Speaker({ file, events -> sounds.open(file.also { if (it.name == SLOW) gate.await() }, events) }, sounds, recording),
        scope,
    )

    private inner class Destination(name: String) : Player.Owner {
        val seat = player.seat(this)
        val file: File by lazy { folder.newFile(name) }

        @Volatile
        var restsAt: Long? = null

        @Volatile
        var ends = 0

        override fun rests(ms: Long) {
            restsAt = ms
        }

        override fun ended() {
            ends++
        }

        override fun lost() = Unit

        fun until(playing: Playing) = runBlocking { withTimeout(TIMEOUT) { seat.heard.first { it?.playing == playing } } }!!

        fun lengthMs() = runBlocking { withTimeout(TIMEOUT) { seat.heard.first { it?.lengthMs != null } } }?.lengthMs

        /** Its recording is opened and plays from [ms]. */
        fun plays(ms: Long = 0): Sounds.Made {
            seat.begin(ms, Playing.Waiting())
            seat.load(file, 1)
            return sounding()
        }

        fun sounding(): Sounds.Made {
            until(Playing.Sounding)
            return sounds.sounding()!!.also { assertEquals(file.name, it.file.name) }
        }
    }

    private val lecture = Destination("lecture")
    private val cards = Destination("cards")

    @After
    fun close() {
        gate.countDown()
        scope.cancel()
    }

    /** The phone's sound is given back, which is right after the silence is told of. */
    private fun givenBack() = runBlocking { withTimeout(TIMEOUT) { sounds.taken.first { it == null } } }

    private fun shortly() = runBlocking { delay(200) }

    @Test
    fun `what one plays stops the other where it was, and each goes on from there when asked`() {
        val first = lecture.plays()
        first.atMs = 12_000

        val second = cards.plays(3_000)
        assertEquals(Playing.Paused(Stop.AWAY), lecture.seat.heard.value?.playing)
        assertEquals(12_000L, lecture.seat.heard.value?.ms)
        assertEquals(12_000L, lecture.restsAt)
        assertTrue(first.closed)
        assertEquals(3_000L, second.atMs)

        second.atMs = 5_000
        lecture.seat.play()
        val again = lecture.sounding()
        assertNotSame(first, again)
        assertEquals(12_000L, again.atMs)
        assertEquals(Playing.Paused(Stop.AWAY), cards.seat.heard.value?.playing)
        assertEquals(5_000L, cards.restsAt)

        cards.seat.playFrom(7_000)
        assertEquals(7_000L, cards.sounding().atMs)
        assertEquals(Playing.Paused(Stop.AWAY), lecture.seat.heard.value?.playing)
    }

    /** The first of the two asked for the phone's sound, and it is not the one to stop. */
    @Test
    fun `what takes the sound away stops the one that has it, and leaves the other as it was`() {
        for ((why, stop) in listOf<Pair<Stop, () -> Unit>>(
            Stop.HEADPHONES to { sounds.lost!!(Stop.HEADPHONES) },
            Stop.OTHER_SOUND to { sounds.lost!!(Stop.OTHER_SOUND) },
            Stop.RECORDING to { recording.value = true },
            Stop.AWAY to { player.hush() },
        )) {
            for ((before, now) in listOf(lecture to cards, cards to lecture)) {
                before.plays()
                before.seat.pause()
                now.plays()

                stop()

                now.until(Playing.Paused(why))
                assertNull("$why", sounds.sounding())
                givenBack()
                assertEquals("$why", Playing.Paused(), before.seat.heard.value?.playing)
                recording.value = false
                shortly()
            }
        }
    }

    @Test
    fun `one that is awaited is stopped as one that sounds is`() {
        lecture.plays()
        cards.seat.begin(0, Playing.Waiting())
        assertEquals(Playing.Paused(Stop.AWAY), lecture.seat.heard.value?.playing)
        assertNull(sounds.sounding())

        player.hush()
        cards.seat.load(cards.file, 1)
        shortly()

        assertEquals(Playing.Paused(Stop.AWAY), cards.seat.heard.value?.playing)
        assertNull(sounds.sounding())
    }

    /** As when the user went on to other evidence while a lecture's recording was on its way. */
    @Test
    fun `a file that comes for the one that is silent does not take the player, and plays once asked for`() {
        lecture.seat.begin(4_000, Playing.Waiting())
        val sounding = cards.plays()
        assertEquals(Playing.Paused(Stop.AWAY), lecture.seat.heard.value?.playing)

        lecture.seat.load(lecture.file, 1)
        shortly()
        assertSame(sounding, cards.sounding())

        lecture.seat.play()
        assertEquals(4_000L, lecture.sounding().atMs)
    }

    /** The bar is there before "재생" is pressed, as with one that came in silence. */
    @Test
    fun `a file that comes while the other sounds has its length, and says when the place is past it`() {
        lecture.seat.begin(4_000, Playing.Waiting())
        val sounding = cards.plays()

        lecture.seat.load(lecture.file, 1)

        assertEquals(60_000L, lecture.lengthMs())
        assertTrue(sounds.made.filter { it.file == lecture.file }.all { it.closed })
        assertEquals(4_000L, lecture.seat.heard.value?.ms)
        assertEquals(Playing.Paused(Stop.AWAY), lecture.seat.heard.value?.playing)
        lecture.seat.begin(90_000, Playing.Paused())
        lecture.seat.load(lecture.file, 2)
        lecture.until(Playing.Paused(Stop.PAST_END))
        assertSame(sounding, cards.sounding())
        assertNotNull("the phone's sound is still held", sounds.lost)
    }

    /** What the closed sound of the one before still tells is of nothing that is open. */
    @Test
    fun `what the sound before tells after another took the player changes neither`() {
        for (late in listOf<(Sounds.Made) -> Unit>({ it.fail() }, { it.die() }, { it.end() })) {
            val old = lecture.plays()
            val sounding = cards.plays()
            late(old)
            assertEquals(Playing.Paused(Stop.AWAY), lecture.seat.heard.value?.playing)
            assertSame(sounding, cards.sounding())
            assertEquals(0, lecture.ends)
        }
    }

    @Test
    fun `one that does not play keeps the player from none`() {
        sounds.unplayable += cards.file.name
        cards.seat.begin(0, Playing.Waiting())
        cards.seat.load(cards.file, 1)
        cards.until(Playing.Unplayable())

        lecture.seat.begin(2_000, Playing.Paused())
        lecture.seat.load(lecture.file, 1)

        assertEquals(60_000L, lecture.lengthMs())
        assertFalse("it is opened to play, and not for its length alone", sounds.made.last().closed)
    }

    /** Opened for its length alone, as another sounds: what cannot be read says so, and what is gone may be fetched yet. */
    @Test
    fun `a file that comes while the other sounds and does not play says so, and one that is gone does not`() {
        val sounding = cards.plays()
        sounds.unplayable += lecture.file.name
        lecture.seat.begin(0, Playing.Paused())
        lecture.seat.load(lecture.file, 1)
        lecture.until(Playing.Unplayable())

        sounds.unplayable.clear()
        lecture.seat.begin(2_000, Playing.Paused())
        lecture.seat.load(folder.root.resolve("gone"), 2)
        shortly()
        assertEquals(Playing.Paused(), lecture.seat.heard.value?.playing)
        assertEquals(2_000L, lecture.seat.heard.value?.ms)
        assertSame(sounding, cards.sounding())
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    @Test
    fun `a file still being opened as the other takes the player does not sound after`() {
        val slow = folder.newFile(SLOW)
        lecture.seat.begin(0, Playing.Waiting())
        lecture.seat.load(slow, 1)
        val sounding = cards.plays()
        gate.countDown()
        shortly()

        assertSame(sounding, sounds.sounding())
        assertEquals(Playing.Paused(Stop.AWAY), lecture.seat.heard.value?.playing)
        assertTrue(sounds.made.filter { it.file == slow }.all { it.closed })
    }

    /** Neither a place gone to, nor a stop meant for it, nor its closing is the other's. */
    @Test
    fun `what happens to the one that is silent leaves the other's sound alone`() {
        lecture.plays()
        val sounding = cards.plays()

        lecture.seat.seek(20_000)
        lecture.seat.nowhere()
        lecture.seat.pause()
        lecture.seat.stop(Stop.AWAY)
        lecture.seat.begin(1_000, Playing.Paused())
        lecture.seat.drop()

        assertSame(sounding, cards.sounding())
        assertNotNull("the phone's sound is still held", sounds.lost)
        sounding.end()
        assertEquals(1, cards.ends)
        assertEquals(0, lecture.ends)
    }

    /** The user thinks over a large file: what comes for the other, unasked, does not answer for them, and what they play does. */
    @Test
    fun `one the user is asked about keeps the player until another is to sound`() {
        lecture.plays()
        lecture.seat.pause()
        cards.seat.begin(0, Playing.Waiting())
        cards.seat.questioned()
        lecture.seat.load(lecture.file, 2)
        cards.seat.agreed()
        assertEquals(Playing.Waiting(), cards.seat.heard.value?.playing)

        cards.seat.questioned()
        lecture.seat.play()
        lecture.sounding()
        cards.seat.agreed()
        cards.seat.load(cards.file, 1)
        shortly()
        assertEquals(Playing.Paused(Stop.AWAY), cards.seat.heard.value?.playing)
        lecture.sounding()
    }

    /** With nothing to stop, a recording opened in silence is opened for its length as ever. */
    @Test
    fun `one opened in silence has its length though the other rests with the player`() {
        val before = lecture.plays()
        before.atMs = 12_000
        lecture.seat.pause()

        cards.seat.begin(2_000, Playing.Paused())
        cards.seat.load(cards.file, 1)

        assertEquals(60_000L, cards.lengthMs())
        assertFalse(sounds.made.last().sounds)
        assertTrue(before.closed)
        lecture.seat.play()
        assertEquals(12_000L, lecture.sounding().atMs)
    }

    private companion object {
        const val SLOW = "slow"
        const val TIMEOUT = 10_000L
    }
}
