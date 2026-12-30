package campuslife.android.play

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** What may sound and what may not, between the asking and the file's coming (#179 decision 4). */
@RunWith(AndroidJUnit4::class)
class PlayerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val sounds = Sounds()
    private val recording = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rested = mutableListOf<Long>()
    private val owner = object : Player.Owner {
        override fun rests(ms: Long) {
            rested += ms
        }

        override fun ended() = Unit

        override fun lost() = Unit
    }
    private val player = Player(Speaker(sounds::open, sounds, recording), scope, Any(), owner)

    @After
    fun close() = scope.cancel()

    private fun shortly() = runBlocking { delay(200) }

    /** Past the next time the player is asked where it is. */
    private fun untilAskedAgain() = runBlocking { delay(600) }

    private fun until(playing: Playing) = runBlocking { withTimeout(10_000) { player.heard.first { it?.playing == playing } } }!!

    private fun sounding(): Sounds.Made {
        until(Playing.Sounding)
        return sounds.sounding()!!
    }

    /** It was asked for while the phone did not record, and is opened only now. */
    @Test
    fun `one asked for just before the phone records does not sound in the recording`() {
        recording.value = true
        shortly()
        player.begin(0, Playing.Waiting())
        player.load(folder.newFile(), 1)
        shortly()

        assertNull(sounds.sounding())
        assertEquals(Playing.Paused(Stop.RECORDING), player.heard.value?.playing)
        assertNull(sounds.lost)

        player.play()
        assertNull(sounds.sounding())
        recording.value = false
        player.play()
        assertNotNull(sounds.sounding())
    }

    @Test
    fun `headphones pulled out while the first file is awaited let no sound follow`() {
        player.begin(0, Playing.Waiting())
        assertNotNull("the headphones are listened for from the asking on", sounds.lost)
        sounds.lost!!(Stop.HEADPHONES)
        player.load(folder.newFile(), 1)
        shortly()

        assertNull(sounds.sounding())
        assertEquals(Playing.Paused(Stop.HEADPHONES), player.heard.value?.playing)
        assertNull(sounds.lost)
    }

    /** Who hears that it stopped looks at once where it rests, as LecturesListenTest does, and does not hold the player's lock. */
    @Test
    fun `where it rests is kept before its silence is told of`() {
        val restedThen = MutableStateFlow<Pair<Playing, Long?>?>(null)
        scope.launch(Dispatchers.Unconfined) {
            player.heard.filterNotNull().collect { restedThen.value = it.playing to rested.lastOrNull() }
        }
        fun toldOf(playing: Playing) = runBlocking { withTimeout(10_000) { restedThen.first { it?.first == playing } } }!!.second
        val file = folder.newFile()
        sounds.lengths[file.name] = 10_000

        player.begin(50_000, Playing.Waiting())
        player.load(file, 1)
        assertEquals("past the end of its file it rests at its start", 0L, toldOf(Playing.Paused(Stop.PAST_END)))

        player.playFrom(2_000)
        sounding().atMs = 4_000
        player.stop(Stop.AWAY)
        assertEquals(4_000L, toldOf(Playing.Paused(Stop.AWAY)))
    }

    /** One place gone to is one change, with the place kept first: who hears of it looks where it rests ([Player.Owner.rests]). */
    @Test
    fun `a place gone to is kept before it is told of, and told of once`() {
        val told = mutableListOf<Pair<Player.Heard, Long?>>()
        val file = folder.newFile()
        sounds.lengths[file.name] = 10_000
        player.begin(0, Playing.Paused())
        player.load(file, 1)
        runBlocking { withTimeout(10_000) { player.heard.first { it?.lengthMs != null } } }
        scope.launch(Dispatchers.Unconfined) { player.heard.filterNotNull().collect { told += it to rested.lastOrNull() } }
        told.clear()

        player.seek(7_000)
        player.seek(50_000)

        assertEquals(listOf(7_000L to 7_000L, 0L to 0L), told.distinctBy { it.first.placed }.map { (heard, rests) -> heard.ms to rests })
    }

    /**
     * What is told with a length from the opening of a ten-second file at [ms], till it stands as [playing]: each the place
     * told and where the player is as it is told.
     */
    private fun toldOfOpening(ms: Long, playing: Playing): List<Pair<Long, Long>> {
        val told = CopyOnWriteArrayList<Pair<Long, Long>>()
        // Unconfined: it looks as each telling is made, and not when this thread gets to it.
        scope.launch(Dispatchers.Unconfined) {
            player.heard.filterNotNull().collect { if (it.lengthMs != null) told += it.ms to sounds.made.last().atMs }
        }
        val file = folder.newFile()
        sounds.lengths[file.name] = 10_000
        player.begin(ms, Playing.Waiting())
        player.load(file, 1)
        until(playing)
        return told
    }

    /** Who hears how long it is looks at once where it is, as LecturesListenTest does. */
    @Test
    fun `its length is told only with the player at its place`() =
        assertEquals(7_000L to 7_000L, toldOfOpening(7_000, Playing.Sounding).first())

    @Test
    fun `no place past its length is told`() =
        assertEquals(listOf(0L to 0L), toldOfOpening(50_000, Playing.Paused(Stop.PAST_END)).distinct())

    @Test
    fun `the phone's player dying does not make the file a broken one, and it plays on when asked`() {
        player.begin(0, Playing.Waiting())
        player.load(folder.newFile(), 1)
        val first = sounding()
        player.playFrom(20_000)
        first.loseServer()
        untilAskedAgain()
        assertEquals("the place is asked for before the news of it", 20_000L, player.heard.value?.ms)
        first.die()

        assertEquals(Playing.Paused(Stop.BROKE_OFF), player.heard.value?.playing)
        assertEquals(20_000L, rested.last())
        assertTrue(first.closed)
        assertNull(sounds.lost)
        shortly()
        assertEquals("nothing is opened before it is asked for", 1, sounds.made.size)

        player.play()
        val second = sounding()
        assertNotSame(first, second)
        assertEquals(20_000L, second.atMs)

        // What dies while it rests is told of no more than it is heard.
        player.pause()
        second.die()
        assertEquals(Playing.Paused(), player.heard.value?.playing)
        player.play()
        assertEquals(20_000L, sounding().atMs)
        assertEquals(3, sounds.made.size)
    }
}
