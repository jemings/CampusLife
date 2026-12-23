package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.data.CachedRow
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.FeedRead
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.lectures.Taken
import campuslife.android.play.Sounds
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.LecturesModel.Refused
import campuslife.android.ui.LecturesModel.Text
import campuslife.android.ui.LecturesRig.Companion.block
import campuslife.android.ui.LecturesRig.Companion.body
import campuslife.android.ui.LecturesRig.Companion.time
import campuslife.android.ui.MaterialsModel.Step
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor
import java.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** A lecture's recordings as they play, stop and say why, and its photos (#179 decisions 4, 6, 7, 8 and 11). */
@RunWith(AndroidJUnit4::class)
class LecturesListenTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var store: ModelStore
    private lateinit var rig: LecturesRig
    private lateinit var model: LecturesModel

    private val sounds get() = rig.sounds

    /** A recording of three parts of a minute each. */
    private val parts = arrayOf(HubRows.part(21, 20, A, 0), HubRows.part(22, 20, B, 1), HubRows.part(23, 20, C, 2))

    @Before
    fun open() {
        store = ModelStore(
            Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
                .allowMainThreadQueries().build(),
        )
        rig = LecturesRig(store.db, folder.root)
        put(
            HubRows.lecture(1, "3주차"),
            HubRows.captured(20, TAKEN, timeline = HubRows.timeline(0, 60_000, 120_000, end = 180_000)),
            HubRows.relation("capture:${id(20)}", "about", "item:${id(1)}"),
            *parts,
        )
        for (blob in listOf(A, B, C)) rig.here(blob, "소리")
        model = followed()
        openLecture()
    }

    @After
    fun close() = store.close()

    private fun put(vararg rows: CachedRow) = rows.forEach(store.db.cache()::put)

    private fun gone(row: CachedRow) = store.db.cache().remove(row.entity, row.id)

    private fun followed(): LecturesModel {
        val scope = store.scope(Dispatchers.Default)
        return rig.model(scope).also { model ->
            for (each in listOf(model.list, model.detail)) scope.launch(start = CoroutineStart.UNDISPATCHED) { each.collect {} }
        }
    }

    private fun <T> eventually(flow: Flow<T>, holds: (T) -> Boolean): T = runBlocking {
        var last: Any? = "nothing"
        try {
            withTimeout(TIMEOUT) { flow.onEach { last = it }.first(holds) }
        } catch (late: TimeoutCancellationException) {
            throw AssertionError("last seen: $last\nopen: ${model.open.value}\nmaterial: ${model.material.value}\nheard: ${model.heard.value}", late)
        }
    }

    private fun openLecture() {
        val list = eventually(model.list) { it?.courses?.isNotEmpty() == true }!!
        model.open(list.courses.single().lectures.single())
        eventually(model.detail) { it?.id == id(1) }
    }

    private fun detail(holds: (LectureDetail) -> Boolean) = eventually(model.detail) { it != null && holds(it) }!!

    private fun listen() = model.listen(detail { it.recordings.isNotEmpty() }.recordings.single())

    /** Waits until it stands so, and returns what sounds then. */
    private fun until(playing: Playing, of: LecturesModel = model): Sounds.Made? {
        eventually(of.heard) { it?.playing == playing }
        return sounds.sounding()
    }

    /** Waits until the part [blob] sounds. */
    private fun sounding(blob: String): Sounds.Made {
        eventually(model.heard) { it?.playing == Playing.Sounding && model.open.value?.material?.key == "blob:$blob" }
        return sounds.sounding()!!.also { assertEquals(blob, it.file.name) }
    }

    private fun stopped(why: Stop?) = assertNull(until(Playing.Paused(why)))

    /** The phone's sound is given back, which is right after the silence is told of. */
    private fun givenBack() {
        eventually(sounds.taken) { it == null }
    }

    private fun place() = model.open.value?.material?.place

    private fun shortly() = runBlocking { delay(200) }

    private fun at(ms: Long, capture: Int = 20) = Locator.MediaTime(1, MediaAnchor.Capture(id(capture)), ms, ms + 1_000)

    @Test
    fun `a recording plays from its start, on through its parts, and stops at its end`() {
        listen()
        val first = sounding(A)
        assertEquals(0L, first.atMs)
        assertEquals(OpenMaterial("blob:$A", null, Place.Time(0), taken = Taken(Instant.parse(TAKEN))), model.open.value?.material)

        first.end()
        val second = sounding(B)
        assertTrue(first.closed)
        assertEquals(0L, second.atMs)
        second.end()
        sounding(C).end()
        stopped(Stop.END)
        assertEquals(Place.Time(60_000), place())
        givenBack()

        model.play()
        assertEquals(0L, sounding(A).atMs)
    }

    @Test
    fun `it rests where the user stops it, and sounds on from there`() {
        listen()
        val sound = sounding(A)
        sound.atMs = 12_000
        eventually(model.heard) { it?.ms == 12_000L }

        model.pause()
        stopped(null)
        assertEquals(Place.Time(12_000), place())

        model.seek(30_000)
        assertNull(sounds.sounding())
        assertEquals(Place.Time(30_000), place())
        model.play()
        assertEquals(30_000L, sounding(A).atMs)
        assertEquals(1, sounds.made.size)
    }

    @Test
    fun `a next part that does not come stops it and says so, and it goes on once it came`() {
        rig.on(B) { flow { emit(Opened.Unavailable(Reason.OFFLINE)) } }
        listen()
        sounding(A).end()

        stopped(Stop.NEXT)
        assertEquals(Step.Unavailable(Reason.OFFLINE), model.material.value?.step)

        rig.here(B, "소리")
        model.retry()
        sounding(B)
    }

    @Test
    fun `a part missing between, and the last one missing, are told and not passed over`() {
        gone(parts[1])
        detail { it.recordings.single().recording.segments.size == 2 }
        listen()
        sounding(A).end()
        stopped(Stop.GAP)
        assertEquals("blob:$A", model.open.value?.material?.key)

        // With nothing to go on into, what is asked for is this part again.
        model.play()
        val again = sounding(A)
        assertEquals(0L, again.atMs)
        again.end()
        stopped(Stop.GAP)

        // It came after all, and what is asked for goes on into it.
        put(parts[1])
        detail { it.recordings.single().recording.segments.size == 3 }
        model.play()
        val second = sounding(B)
        gone(parts[2])
        detail { it.recordings.single().recording.segments.size == 2 }
        second.end()
        stopped(Stop.GAP)
    }

    /** What played would be in the recording. */
    @Test
    fun `nothing plays while the phone records, nor again of itself after`() {
        listen()
        sounding(A).atMs = 5_000
        eventually(model.heard) { it?.ms == 5_000L }

        rig.recording.value = true
        stopped(Stop.RECORDING)
        model.play()
        model.cite(at(70_000))
        shortly()
        assertNull(sounds.sounding())
        stopped(Stop.RECORDING)
        assertEquals("blob:$B", model.open.value?.material?.key)

        rig.recording.value = false
        shortly()
        assertNull(sounds.sounding())
        model.play()
        assertEquals(10_000L, sounding(B).atMs)
    }

    @Test
    fun `the next part, when the phone begins to record while it is awaited, does not sound`() {
        rig.on(B) { flow { delay(300); emit(Opened.Ready(folder.root.resolve(B))) } }
        listen()
        sounding(A).end()
        until(Playing.Waiting(goingOn = true))
        rig.recording.value = true

        stopped(Stop.RECORDING)
        eventually(model.material) { it?.step is Step.Showing && it.subject.key == "blob:$B" }
        shortly()
        assertNull(sounds.sounding())
        stopped(Stop.RECORDING)
    }

    /** Who presses a line wants to hear it; the bar only moves the place. */
    @Test
    fun `a line of the transcript pressed plays from its time, though it was silent, ended or stopped at a gap`() {
        listen()
        val sound = sounding(A)
        model.playFrom(4_000)
        assertEquals(4_000L, sounding(A).atMs)

        model.pause()
        model.seek(8_000)
        model.goTo(9_000)
        assertEquals(Place.Time(9_000), place())
        assertEquals(Playing.Paused(), model.heard.value?.playing)
        assertNull(sounds.sounding())
        model.playFrom(5_000)
        assertEquals(5_000L, sounding(A).atMs)

        gone(parts[1])
        detail { it.recordings.single().recording.segments.size == 2 }
        sound.end()
        stopped(Stop.GAP)
        model.playFrom(6_000)
        assertEquals(6_000L, sounding(A).atMs)

        model.goTo(121_000)
        val last = sounding(C)
        last.end()
        stopped(Stop.END)
        model.playFrom(7_000)
        assertEquals(last, sounding(C))
        assertEquals(7_000L, last.atMs)

        rig.recording.value = true
        stopped(Stop.RECORDING)
        model.playFrom(9_000)
        stopped(Stop.RECORDING)
        assertEquals(Place.Time(9_000), place())
    }

    @Test
    fun `a call, the headphones and leaving the screen each stop it, say so, and give the sound back`() {
        listen()
        sounding(A)
        for ((why, stop) in listOf<Pair<Stop, () -> Unit>>(
            Stop.OTHER_SOUND to { sounds.lost!!(Stop.OTHER_SOUND) },
            Stop.HEADPHONES to { sounds.lost!!(Stop.HEADPHONES) },
            Stop.AWAY to { model.hush() },
        )) {
            stop()
            stopped(why)
            assertNull(sounds.lost)
            model.play()
            sounding(A)
        }

        model.pause()
        sounds.free = false
        model.play()
        stopped(Stop.OTHER_SOUND)
    }

    @Test
    fun `a recording that is still coming does not sound once the screen was left`() {
        model.hush()
        rig.on(A) { flow { delay(300); emit(Opened.Ready(folder.root.resolve(A))) } }
        listen()
        until(Playing.Waiting())
        model.hush()

        stopped(Stop.AWAY)
        eventually(model.material) { it?.step is Step.Showing }
        shortly()
        stopped(Stop.AWAY)
        model.play()
        sounding(A)
    }

    /** Another app is not to be silent for as long as the user thinks it over. */
    @Test
    fun `while the user is asked whether to fetch a large file the phone's sound is let go, and is taken as they say yes`() {
        val large = { rig.on(A) { flow { emit(Opened.Large(60_000_000)) } } }
        val comes = { rig.on(A) { flow { delay(300); emit(Opened.Ready(folder.root.resolve(A))) } } }
        large()
        listen()
        until(Playing.Undecided())
        // It is let go right after that is told, on another thread.
        shortly()
        assertNull(sounds.lost)
        comes()
        model.fetchLarge()
        assertEquals(Playing.Waiting(), model.heard.value?.playing)
        assertNotNull(sounds.lost)
        sounding(A)

        // Who left meanwhile hears nothing for their yes.
        model.close()
        large()
        listen()
        until(Playing.Undecided())
        model.hush()
        comes()
        model.fetchLarge()
        eventually(model.material) { it?.step is Step.Showing }
        shortly()
        stopped(Stop.AWAY)
        assertNull(sounds.lost)
    }

    @Test
    fun `a time cited plays from there, in whichever part it is, and in the one open at once`() {
        detail { it.recordings.isNotEmpty() }
        model.cite(at(70_000))
        val sound = sounding(B)
        assertEquals(10_000L, sound.atMs)

        model.pause()
        model.cite(Locator.MediaTime(1, MediaAnchor.Blob(B), 20_000, 21_000))
        assertEquals(20_000L, sounding(B).atMs)
        assertEquals(1, sounds.made.size)
    }

    @Test
    fun `a time that is not here says which it is`() {
        put(
            HubRows.captured(30, TAKEN, origin = "import"),
            HubRows.attachment(31, 30, SUBTITLES, "file", "자막.vtt", "text/vtt"),
            HubRows.attachment(32, 30, VIDEO, "file", "영상.mp4", "video/mp4"),
            HubRows.relation("capture:${id(30)}", "about", "item:${id(1)}"),
        )
        gone(parts[1])
        detail { it.files.size == 2 && it.recordings.single().recording.segments.size == 2 }

        for ((cited, why) in listOf(
            at(70_000) to Refused.NO_TIME,
            at(0, capture = 77) to Refused.NOT_HERE,
            Locator.MediaTime(1, MediaAnchor.Blob(SUBTITLES), 0, 1) to Refused.NO_SOUND,
            Locator.MediaTime(1, MediaAnchor.Blob(VIDEO), 0, 1) to Refused.NO_SOUND,
        )) {
            model.dismissRefused()
            model.cite(cited)
            assertEquals("$cited", why, model.refused.value)
        }
        assertNull(model.open.value?.material)
        assertEquals(emptyList<Sounds.Made>(), sounds.made)
    }

    @Test
    fun `a place on the whole recording is gone to in its part, sounding or not as it was`() {
        listen()
        sounding(A)
        model.goTo(130_000)
        assertEquals(10_000L, sounding(C).atMs)

        model.pause()
        model.goTo(65_000)
        eventually(model.heard) { it?.lengthMs != null }
        assertEquals(Place.Time(5_000), place())
        assertEquals("blob:$B", model.open.value?.material?.key)
        stopped(null)

        gone(parts[0])
        detail { it.recordings.single().recording.segments.size == 2 }
        model.goTo(1_000)
        stopped(Stop.ABSENT)
        assertEquals("blob:$B", model.open.value?.material?.key)
    }

    /** Contract decision 8. */
    @Test
    fun `it comes back at its place in a process after this one, silent`() {
        listen()
        sounding(A).end()
        sounding(B).atMs = 7_000
        eventually(model.heard) { it?.ms == 7_000L }
        val saved = model.saved()!!

        val again = followed()
        again.restore(saved)

        eventually(again.heard) { it?.lengthMs != null }
        assertEquals(OpenMaterial("blob:$B", null, Place.Time(7_000), taken = Taken(Instant.parse(TAKEN))), again.open.value?.material)
        assertEquals(Playing.Paused(), again.heard.value?.playing)
        assertEquals(7_000L, sounds.made.last().atMs)
        assertFalse(sounds.made.last().sounds)
    }

    @Test
    fun `a purge stops and closes it, of its file, of its lecture, and as another Hub is moved to`() {
        listen()
        val sound = sounding(A)
        gone(parts[0])
        eventually(model.material) { it?.step == Step.Purged }
        eventually(model.heard) { it == null }
        assertTrue(sound.closed)
        givenBack()

        detail { it.recordings.single().recording.segments.size == 2 }
        put(parts[0])
        detail { it.recordings.single().recording.segments.size == 3 }
        listen()
        val again = sounding(A)
        gone(HubRows.lecture(1, "3주차"))
        eventually(model.open) { it != null && it.material == null }
        assertTrue(again.closed)

        detail { it.lecture == null }
        put(HubRows.lecture(1, "3주차"))
        detail { it.lecture != null }
        listen()
        val last = sounding(A)
        rig.moves.value++
        eventually(model.open) { it == null }
        assertTrue(last.closed)
        assertNull(model.heard.value)
    }

    /** The trash gives back, and what the feed has not said yet may still be there. */
    @Test
    fun `it plays on while its lecture is in the trash, and as the feed is read again`() {
        listen()
        val sound = sounding(A)
        put(HubRows.lecture(1, "3주차", deleted = true))
        detail { it.trashed }
        rig.feed.value = FeedRead.AGAIN
        store.db.cache().clear()
        detail { it.read == FeedRead.AGAIN && it.recordings.isEmpty() }
        shortly()

        assertTrue(sound.sounds)
        assertEquals(sound, sounding(A))
    }

    /** The player holds the file itself, so what the app prunes meanwhile is heard to its end. */
    @Test
    fun `a copy pruned while it plays plays on, and one gone before it opened is fetched again`() {
        listen()
        val sound = sounding(A)
        folder.root.resolve(A).delete()
        sound.atMs = 40_000
        eventually(model.heard) { it?.ms == 40_000L }
        assertEquals(sound, sounding(A))

        var fetched = 0
        rig.on(B) {
            flow {
                val file = folder.root.resolve(B)
                if (fetched++ == 0) file.delete() else file.writeText("소리")
                emit(Opened.Ready(file))
            }
        }
        sound.end()
        sounding(B)
        assertEquals(2, fetched)
    }

    @Test
    fun `a file the phone does not play, or that fails as it plays, says so and stays so`() {
        sounds.unplayable += A
        listen()
        assertNull(until(Playing.Unplayable()))
        model.play()
        model.playFrom(1_000)
        assertNull(until(Playing.Unplayable()))

        model.goTo(61_000)
        eventually(model.heard) { it?.lengthMs != null }
        model.play()
        val sound = sounding(B)
        sound.fail()
        assertNull(until(Playing.Unplayable()))
        assertTrue(sound.closed)
        givenBack()
    }

    @Test
    fun `a time past the end of its file is told, and plays from the start when asked`() {
        sounds.lengths[A] = 10_000
        detail { it.recordings.isNotEmpty() }
        model.cite(at(50_000))

        stopped(Stop.PAST_END)
        assertEquals(Place.Time(0), place())
        model.play()
        assertEquals(0L, sounding(A).atMs)
    }

    /** Proof: how often the place is not there yet as the word is, over one lecture. */
    @Test
    fun `proof - past the end, over and over`() {
        sounds.lengths[A] = 10_000
        detail { it.recordings.isNotEmpty() }
        var early = 0
        repeat(3_000) {
            model.cite(at(50_000))
            stopped(Stop.PAST_END)
            if (place() != Place.Time(0)) early++
            model.close()
            eventually(model.heard) { it == null }
        }
        assertEquals("of 3000 the place was not there yet", 0, early)
    }

    /** Proof: the same of a store, a lecture and a model made anew each time, as the test has them. */
    @Test
    fun `proof - past the end, each time from the start`() {
        var early = 0
        repeat(300) {
            close()
            open()
            sounds.lengths[A] = 10_000
            detail { it.recordings.isNotEmpty() }
            model.cite(at(50_000))
            stopped(Stop.PAST_END)
            if (place() != Place.Time(0)) early++
        }
        assertEquals("of 300 the place was not there yet", 0, early)
    }

    @Test
    fun `a time past the end of the file already open is told too, sounding or not, and nothing else plays`() {
        sounds.lengths[A] = 10_000
        listen()
        sounding(A)
        for (rests in listOf(false, true)) {
            if (rests) model.pause()
            model.cite(at(50_000))
            stopped(Stop.PAST_END)
            assertEquals(Place.Time(0), place())
            assertEquals("blob:$A", model.open.value?.material?.key)
            model.play()
            assertEquals(0L, sounding(A).atMs)
        }
    }

    /** What it is says that nothing follows it, not that it has a name; and that is known while the rows are read again. */
    @Test
    fun `an audio file without a name ends as one with a name does, and plays again`() {
        put(
            HubRows.captured(30, TAKEN, origin = "import"),
            HubRows.attachment(32, 30, IMPORTED, "file", null, "audio/mp4"),
            HubRows.relation("capture:${id(30)}", "about", "item:${id(1)}"),
        )
        rig.here(IMPORTED, "소리")
        model.view(detail { it.files.size == 1 }.files.single())
        sounding(IMPORTED).end()
        stopped(Stop.END)
        model.play()
        val again = sounding(IMPORTED)
        assertEquals(0L, again.atMs)
        assertEquals(model.open.value, lectureOf(model.saved()!!))

        rig.feed.value = FeedRead.AGAIN
        store.db.cache().clear()
        detail { it.read == FeedRead.AGAIN && it.files.isEmpty() }
        again.end()
        stopped(Stop.END)
    }

    /** Decision 7: the file goes by its type, and Material's rules are what they were. */
    @Test
    fun `an audio file plays from its row and a picture opens, and a video does neither`() {
        put(
            HubRows.captured(30, TAKEN, origin = "import"),
            HubRows.attachment(31, 30, VIDEO, "file", "영상.mp4", "video/mp4"),
            HubRows.attachment(32, 30, IMPORTED, "file", "강의.m4a", "audio/mp4"),
            HubRows.attachment(33, 30, PICTURE, "file", "판서.png", "image/png"),
            HubRows.relation("capture:${id(30)}", "about", "item:${id(1)}"),
        )
        rig.here(IMPORTED, "소리")
        rig.here(PICTURE, "그림")
        val files = detail { it.files.size == 3 }.files.associateBy { it.attachment.originalFilename }

        model.view(files.getValue("영상.mp4"))
        assertEquals(Refused.NOT_OPENING, model.refused.value)

        model.view(files.getValue("강의.m4a"))
        val sound = sounding(IMPORTED)
        assertEquals(OpenMaterial("blob:$IMPORTED", "강의.m4a", Place.Time(0)), model.open.value?.material)
        model.cite(Locator.MediaTime(1, MediaAnchor.Blob(IMPORTED), 9_000, 9_500))
        assertEquals(9_000L, sound.atMs)
        sound.end()
        stopped(Stop.END)
        model.play()
        assertEquals(0L, sounding(IMPORTED).atMs)

        model.view(files.getValue("판서.png"))
        eventually(model.material) { it?.step is Step.Showing && it.subject.key == "blob:$PICTURE" }
        assertEquals(Place.Whole, place())
        assertTrue(sound.closed)
        assertNull(model.heard.value)
    }

    @Test
    fun `a photo opens whole, from its row and as it is cited, and comes back so`() {
        put(HubRows.attachment(24, 20, PHOTO, "photo", more = ""","captured_at":"2026-03-02T01:10:00.000Z""""))
        rig.here(PHOTO, "그림")
        val photo = detail { it.photos.isNotEmpty() }.photos.single()
        val open = OpenMaterial("blob:$PHOTO", null, Place.Whole, taken = Taken(Instant.parse("2026-03-02T01:10:00Z")))

        model.see(photo)
        eventually(model.material) { it?.step is Step.Showing }
        assertEquals(open, model.open.value?.material)

        model.close()
        model.cite(Locator.ImageRegion(1, PHOTO, JsonArray(listOf(0, 0, 1, 1).map(::JsonPrimitive))))
        eventually(model.material) { it?.step is Step.Showing }
        assertEquals(open, model.open.value?.material)
        assertEquals(model.open.value, lectureOf(model.saved()!!))
    }

    @Test
    fun `the transcript is of the part that plays, and one made anew does not take its place`() {
        rig.here(SPOKEN, body(block("a", "연결 리스트입니다", "segment", time(A, 0, 4_000))))
        rig.here(ANEW, body(block("a", "다시 만든 전사", "segment", time(A, 0, 4_000))))
        put(HubRows.artifact(51, "transcript", "blob:$A", SPOKEN))
        listen()
        eventually(model.transcriptText) { it?.step is Text.Shown }
        assertEquals(id(51), model.transcript.value?.version?.id)

        put(HubRows.artifact(52, "transcript", "blob:$A", ANEW, "2026-03-03T05:00:00.000Z"))
        shortly()
        assertEquals(id(51), model.transcriptText.value?.version?.id)
        assertFalse(ANEW in rig.asked)

        // A purge of the one read leaves the other to be read.
        gone(HubRows.artifact(51, "transcript", "blob:$A", SPOKEN))
        eventually(model.transcriptText) { it?.version?.id == id(52) && it.step is Text.Shown }

        sounding(A).end()
        val none = eventually(model.transcript) { it?.blob == B }
        assertEquals(LecturesModel.Spoken(B, null, FeedRead.WHOLE), none)
        assertNull(model.transcriptText.value)
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val TAKEN = "2026-03-02T01:00:00.000Z"
        val A = "a1".repeat(32)
        val B = "b1".repeat(32)
        val C = "c1".repeat(32)
        val PHOTO = "d1".repeat(32)
        val IMPORTED = "d2".repeat(32)
        val PICTURE = "d3".repeat(32)
        val VIDEO = "d4".repeat(32)
        val SUBTITLES = "d5".repeat(32)
        val SPOKEN = "e1".repeat(32)
        val ANEW = "e2".repeat(32)
    }
}
