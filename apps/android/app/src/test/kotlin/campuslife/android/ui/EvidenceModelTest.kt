package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.lectures.Place
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.play.Player
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.ui.MaterialsModel.Step
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Two places that each have evidence open, at the app's one player (#236 decisions 10 and 11): two "강의" stand for them. */
@RunWith(AndroidJUnit4::class)
class EvidenceModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var store: ModelStore
    private lateinit var rig: LecturesRig
    private lateinit var one: LecturesModel
    private lateinit var other: LecturesModel
    private val sounds get() = rig.sounds

    @Before
    fun open() {
        store = ModelStore(
            Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
                .allowMainThreadQueries().build(),
        )
        rig = LecturesRig(store.db, folder.root)
        for ((at, blob) in listOf(1 to A, 2 to B)) {
            rig.here(blob, "소리")
            for (row in listOf(
                HubRows.lecture(at, "${at}주차"),
                HubRows.captured(20 + at, TAKEN),
                HubRows.relation("capture:${id(20 + at)}", "about", "item:${id(at)}"),
                HubRows.part(30 + at, 20 + at, blob, 0),
            )) store.db.cache().put(row)
        }
        val player = rig.onePlayer(store.scope(Dispatchers.Default))
        one = opened(1, player)
        other = opened(2, player)
    }

    @After
    fun close() = store.close()

    /** A destination with the lecture [at] open. */
    private fun opened(at: Int, player: Player): LecturesModel {
        val scope = store.scope(Dispatchers.Default)
        val model = rig.model(scope, player)
        for (each in listOf(model.list, model.detail)) scope.launch(start = CoroutineStart.UNDISPATCHED) { each.collect {} }
        val lectures = eventually(model.list) { list -> list != null && list.courses.sumOf { it.lectures.size } == 2 }!!
        model.open(lectures.courses.flatMap { it.lectures }.single { it.id == id(at) })
        eventually(model.detail) { it?.id == id(at) && it.recordings.isNotEmpty() }
        return model
    }

    private fun <T> eventually(flow: Flow<T>, holds: (T) -> Boolean): T = runBlocking { withTimeout(TIMEOUT) { flow.first(holds) } }

    private fun LecturesModel.listen() = listen(detail.value!!.recordings.single())

    private fun LecturesModel.until(playing: Playing) = eventually(heard) { it?.playing == playing }!!

    private fun sounding(blob: String) = sounds.sounding()!!.also { assertEquals(blob, it.file.name) }

    @Test
    fun `evidence stays open where it was heard as another destination plays, and goes on there`() {
        one.listen()
        one.until(Playing.Sounding)
        sounding(A).atMs = 12_000

        other.listen()

        other.until(Playing.Sounding)
        sounding(B)
        assertEquals(Playing.Paused(Stop.AWAY), one.heard.value?.playing)
        assertEquals("blob:$A", one.open.value?.material?.key)
        assertEquals(Place.Time(12_000), one.open.value?.material?.place)
        assertEquals("blob:$A", one.transcript.value?.blob)
        one.play()
        one.until(Playing.Sounding)
        assertEquals(12_000L, sounding(A).atMs)
    }

    @Test
    fun `what is left, closed or purged of the one that is silent leaves the other sounding`() {
        one.listen()
        one.until(Playing.Sounding)
        other.listen()
        other.until(Playing.Sounding)
        val sound = sounding(B)

        one.hush()
        store.db.cache().remove("attachment", id(31))
        eventually(one.material) { it?.step == Step.Purged }
        eventually(one.heard) { it == null }
        one.close()
        one.leave()

        assertSame(sound, sounds.sounding())
        assertEquals(Playing.Sounding, other.heard.value?.playing)
        other.hush()
        assertEquals(Playing.Paused(Stop.AWAY), other.heard.value?.playing)
        assertNull(sounds.sounding())
    }

    /** The file one rests in may be freed or cleared meanwhile: what sounds holds its own, and the one asked for later is fetched. */
    @Test
    fun `a copy gone while another plays is fetched again as it is asked for`() {
        one.listen()
        one.until(Playing.Sounding)
        val first = sounding(A)
        other.listen()
        other.until(Playing.Sounding)
        assertTrue(first.closed)
        val copy = folder.root.resolve(A)
        assertTrue(copy.delete())
        rig.on(A) { flow { emit(Opened.Ready(copy.apply { writeText("소리") })) } }

        one.play()

        one.until(Playing.Sounding)
        sounding(A)
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val TAKEN = "2026-03-02T01:00:00.000Z"
        val A = "a1".repeat(32)
        val B = "b1".repeat(32)
    }
}
