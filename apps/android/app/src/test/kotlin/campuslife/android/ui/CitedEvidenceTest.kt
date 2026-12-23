package campuslife.android.ui

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.EvidenceRows
import campuslife.android.EvidenceRows.timeOf
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.FeedRead
import campuslife.android.data.MaterialShelf
import campuslife.android.lectures.Place
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.ui.LecturesModel.Refused
import campuslife.android.ui.MaterialsModel.Step
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Evidence opened where a list cites it (#236 decisions 8 to 12): from which rows, only while it is cited, and why not. */
@RunWith(AndroidJUnit4::class)
class CitedEvidenceTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var store: ModelStore
    private lateinit var rig: LecturesRig
    private val held = Held()
    private val reads = Reads()
    private val sounds get() = rig.sounds

    /** The card whose answer shows; null before that. */
    private val answered = MutableStateFlow<String?>(CARD)

    @Before
    fun open() {
        store = ModelStore(
            Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
                .allowMainThreadQueries().setQueryExecutor(reads).build(),
        )
        for (row in EvidenceRows.rows) store.db.cache().put(row)
        rig = LecturesRig(store.db, folder.root)
        for ((sha256, body) in EvidenceRows.bodies) rig.here(sha256, body)
    }

    @After
    fun close() {
        held.release()
        reads.release()
        store.close()
        reads.close()
    }

    private fun list() = rig.cited(store.scope(Dispatchers.Default))

    private fun cards() = rig.cited(store.scope(Dispatchers.Default), cites = { answered.value }, turns = answered)

    private fun <T> eventually(flow: Flow<T>, holds: (T) -> Boolean): T = runBlocking { withTimeout(TIMEOUT) { flow.first(holds) } }

    private fun CitedEvidence.shows(which: (Step.Showing) -> Boolean = { true }): Step.Showing =
        eventually(evidence.material) { session -> (session?.step as? Step.Showing)?.let(which) == true }!!.step as Step.Showing

    /** Once the rows here are those asked for, when they are not of [played]: they are always to be. */
    private fun CitedEvidence.losesRows(played: Locator = PLAYED) {
        if (played !in state.value.locators) eventually(found) { it != null && played !in it.of }
    }

    /** A list that has [played] sounding, and a page pressed whose file has no name until the latch is counted down. */
    private fun naming(played: Locator = PLAYED, before: CitedEvidence.() -> Unit = {}): Pair<CitedEvidence, CountDownLatch> {
        val named = CountDownLatch(1)
        val list = rig.cited(
            store.scope(Dispatchers.IO),
            named = { sha256 ->
                named.await(TIMEOUT, TimeUnit.MILLISECONDS)
                MaterialShelf(store.db).named(sha256)
            },
        )
        list.cite(played)
        list.sounds()
        list.before()
        list.cite(EvidenceRows.page)
        eventually(list.state) { it.asked == null && it.open?.locator == EvidenceRows.page }
        return list to named
    }

    /** What is [pressed] on what plays as a page is being named stays, and is of [open]: the page does not open. */
    private fun givesUpThePage(open: Locator = PLAYED, pressed: CitedEvidence.() -> Unit) {
        val (list, named) = naming()
        list.pressed()
        val material = list.state.value.material?.key
        named.countDown()
        val opened = runBlocking { withTimeoutOrNull(1_000) { list.state.first { it.material?.key == "blob:${EvidenceRows.PDF}" } } }
        assertNull("the page opened", opened)
        assertEquals(open, list.state.value.open?.locator)
        assertEquals(material, list.state.value.material?.key)
    }

    private fun CitedEvidence.sounds() = eventually(evidence.heard) { it?.playing == Playing.Sounding }!!

    /** [blob] sounds, and not what sounded before it. */
    private fun CitedEvidence.sounds(blob: String) = runBlocking {
        withTimeout(TIMEOUT) { while (rig.sounds.sounding()?.file?.name != blob) delay(5) }
        sounds()
    }

    private fun CitedEvidence.refuses(why: Refused) = eventually(evidence.refused) { it == why }

    /** Long enough for what is not to happen to have happened. */
    private fun shortly() = runBlocking { delay(300) }

    @Test
    fun `each kind of evidence opens at its place from the rows that hold what is cited`() {
        val list = list()

        list.cite(EvidenceRows.page)
        assertEquals(EvidenceRows.PDF, list.shows().file.name)
        assertEquals(Place.Page(6), list.state.value.material?.place)
        assertEquals("과제.pdf", list.state.value.material?.name)

        list.cite(EvidenceRows.slide)
        eventually(list.evidence.material) { (it?.step as? Step.Showing)?.file?.name == EvidenceRows.RENDITION }
        val slide = eventually(list.state) { (it.material?.place as? Place.Slide)?.counted != null }.material!!
        assertEquals(6, (slide.place as Place.Slide).first(EvidenceRows.SLIDES))

        list.cite(EvidenceRows.time)
        eventually(list.evidence.heard) { it?.playing == Playing.Sounding }
        assertEquals(EvidenceRows.SECOND, sounds.sounding()!!.file.name)
        assertEquals(10_000L, sounds.sounding()!!.atMs)

        list.cite(EvidenceRows.photo)
        eventually(list.evidence.material) { (it?.step as? Step.Showing)?.file?.name == EvidenceRows.PHOTO }
        assertEquals(Place.Whole, list.state.value.material?.place)
        eventually(list.evidence.heard) { it == null }
        assertNull(sounds.sounding())

        list.cite(EvidenceRows.file)
        eventually(list.evidence.material) { (it?.step as? Step.Showing)?.file?.name == EvidenceRows.PDF }
        assertEquals(Place.Page(0), list.state.value.material?.place)

        list.close()
        assertEquals(CitedEvidence.State(), list.state.value)
    }

    @Test
    fun `a recording cited by one of its parts plays as a whole, and an audio file as itself`() {
        val list = list()

        list.cite(timeOf(MediaAnchor.Blob(EvidenceRows.FIRST), 50_000))
        list.sounds()
        sounds.sounding()!!.end()
        eventually(list.state) { it.material?.key == "blob:${EvidenceRows.SECOND}" }
        list.sounds(EvidenceRows.SECOND)

        list.cite(timeOf(MediaAnchor.Blob(EvidenceRows.SOUND), 9_000))
        eventually(list.state) { it.material?.key == "blob:${EvidenceRows.SOUND}" }
        list.sounds(EvidenceRows.SOUND)
        assertEquals(9_000L, sounds.sounding()!!.atMs)
    }

    /** #236 decision 9. */
    @Test
    fun `no evidence of any kind opens before the answer shows, nor for a card that is no longer asked about`() {
        val cards = cards()
        for (shown in listOf(null, OTHER)) {
            answered.value = shown
            // What was told of the card before is over: only the press itself is judged.
            shortly()
            for (cited in EVERY) for (under in listOf(CARD, CitedEvidence.ALWAYS)) {
                cards.cite(cited, under)
                shortly()
                assertEquals("$cited of $under with $shown", CitedEvidence.State(), cards.state.value)
                assertNull("$cited of $under with $shown", cards.evidence.material.value)
            }
        }
        assertEquals(emptyList<String>(), rig.asked.toList())
        assertEquals(0, sounds.made.size)
    }

    @Test
    fun `evidence closes and falls silent as its card goes`() {
        val cards = cards()
        for (cited in EVERY) {
            answered.value = CARD
            cards.cite(cited, CARD)
            if (cited == EvidenceRows.time) cards.sounds() else cards.shows()

            answered.value = OTHER

            eventually(cards.evidence.material) { it == null }
            eventually(cards.state) { it == CitedEvidence.State() }
            assertNull(sounds.sounding())
        }
    }

    /** What comes of a press after its card went, whichever thread was faster. */
    @Test
    fun `evidence looked up, named or fetched as its card goes does not open`() {
        val cards = rig.cited(store.scope(held), cites = { answered.value }, turns = answered)
        for (cited in EVERY) for (steps in 0..6) {
            answered.value = CARD
            settle()
            cards.cite(cited, CARD)
            repeat(steps) {
                runBlocking { delay(20) }
                held.runLast()
            }
            answered.value = OTHER
            settle()
            assertNull("$cited after $steps", cards.evidence.material.value)
            assertNull("$cited after $steps", cards.evidence.heard.value)
            assertEquals("$cited after $steps", CitedEvidence.State(), cards.state.value)
        }
        assertNull(sounds.sounding())
    }

    @Test
    fun `a recording or a page still looked up as its destination is left does not open`() {
        val list = rig.cited(store.scope(held))
        settle()
        list.cite(EvidenceRows.time)
        list.hush()
        settle()
        assertEquals(CitedEvidence.State(), list.state.value)
        assertNull(list.evidence.heard.value)
        assertEquals(0, sounds.made.size)

        list.cite(EvidenceRows.page)
        list.hush()
        settle()
        assertEquals(CitedEvidence.State(), list.state.value)
        assertNull(list.evidence.material.value)
    }

    /** It plays from its start once opened, though it is cited as a document (#265). */
    @Test
    fun `an audio file cited as a document and still looked up does not sound once its destination is left`() {
        val list = rig.cited(store.scope(held))
        settle()
        list.cite(Locator.Document(1, EvidenceRows.SOUND))

        list.hush()
        settle()

        assertEquals(0, sounds.made.size)
    }

    /** Its rows are read and the file's name is not yet (#265). */
    @Test
    fun `a page whose file is being named as its destination is left does not open, and what was open stays`() {
        val list = rig.cited(store.scope(held))
        settle()
        list.cite(EvidenceRows.photo)
        settle()
        val before = list.state.value
        assertEquals(EvidenceRows.photo, before.open?.locator)

        list.cite(EvidenceRows.page)
        runBlocking {
            withTimeout(TIMEOUT) {
                // One at a time: what names the file is held as soon as the page is taken for open.
                while (list.state.value.open?.locator != EvidenceRows.page) if (!held.runLast()) delay(5)
            }
        }
        assertEquals(before.material, list.state.value.material)
        list.hush()
        settle()

        assertEquals(before, list.state.value)
    }

    @Test
    fun `a page pressed twice as its file is being named, and left, leaves what was open before`() {
        val list = rig.cited(store.scope(held))
        settle()
        list.cite(EvidenceRows.photo)
        settle()
        val before = list.state.value

        list.cite(EvidenceRows.page)
        runBlocking {
            withTimeout(TIMEOUT) { while (list.state.value.open?.locator != EvidenceRows.page) if (!held.runLast()) delay(5) }
        }
        // Its rows are read already, so the one run given last takes it for open again.
        list.cite(EvidenceRows.page)
        held.runLast()
        assertNull(list.state.value.asked)
        list.hush()
        settle()

        assertEquals(before, list.state.value)
    }

    /** Runs what is held, with what the store's own threads bring to it. */
    private fun settle() = repeat(5) {
        held.runAll()
        runBlocking { delay(20) }
    }

    /** What a screen draws is told in parts: the card may be another before the evidence is told closed. */
    @Test
    fun `what shows is of the card that is drawn, and an original being saved shows whatever is`() {
        val cards = cards()
        cards.cite(EvidenceRows.page, CARD)
        cards.shows()
        val state = cards.state.value
        val session = cards.evidence.material.value

        assertEquals(session, state.shown(session, CARD))
        for (other in listOf(OTHER, null)) {
            assertNull(state.shown(session, other))
            assertNull(state.materialUnder(other))
        }
        val saving = session!!.copy(purpose = MaterialsModel.Purpose.Export, step = Step.Saving)
        assertEquals(saving, state.shown(saving, OTHER))
    }

    @Test
    fun `an original being saved is saved though its card goes`() {
        val cards = cards()
        cards.cite(EvidenceRows.page, CARD)
        val subject = cards.shows().let { cards.evidence.material.value!!.subject }
        cards.evidence.export(subject)
        eventually(cards.evidence.material) { it?.step == Step.Choosing }

        answered.value = OTHER
        shortly()
        assertEquals(Step.Choosing, cards.evidence.material.value?.step)
        cards.evidence.chosen(subject.key, TARGET)

        eventually(cards.evidence.material) { it?.step == Step.Saved }
        assertEquals(listOf("%PDF-1.7" to TARGET), rig.saved.toList())
        cards.close()
        assertEquals(CitedEvidence.State(), cards.state.value)
    }

    /** D40: what is not here is called gone only once the whole feed was read. */
    @Test
    fun `evidence that is not here says why, and how much of the feed that is of`() {
        // The part between the two was purged.
        store.db.cache().put(HubRows.captured(50, "2026-03-02T03:00:00.000Z", timeline = HubRows.timeline(0, 60_000, 120_000, end = 180_000)))
        store.db.cache().put(HubRows.part(51, 50, "e1".repeat(32), 0))
        store.db.cache().put(HubRows.part(52, 50, "e3".repeat(32), 2))
        val list = list()
        val none = "ee".repeat(32)
        val cites = listOf(
            Locator.Slide(1, none, 1) to Refused.NOT_HERE,
            EvidenceRows.photo.copy(blob = none) to Refused.NOT_HERE,
            Locator.Document(1, none) to Refused.NOT_HERE,
            timeOf(MediaAnchor.Capture(id(99)), 0) to Refused.NOT_HERE,
            timeOf(MediaAnchor.Blob(none), 0) to Refused.NOT_HERE,
            timeOf(MediaAnchor.Capture(id(50)), 70_000) to Refused.NO_TIME,
            timeOf(MediaAnchor.Blob(EvidenceRows.SUBTITLE), 0) to Refused.NO_SOUND,
            Locator.Document(1, EvidenceRows.SUBTITLE) to Refused.NOT_OPENING,
        )
        for (read in listOf(FeedRead.UNKNOWN, FeedRead.AGAIN, FeedRead.WHOLE)) {
            rig.feed.value = read
            for ((cited, why) in cites) {
                list.dismissRefused()
                list.cite(cited)

                assertEquals(cited, eventually(list.state) { it.refused != null }.refused?.locator)
                list.refuses(if (why == Refused.NOT_HERE && read == FeedRead.WHOLE) Refused.GONE else why)
                eventually(list.found) { it?.read == read && cited in it.of }
                assertNull(list.evidence.material.value)
            }
        }
        list.dismissRefused()
        assertNull(list.evidence.refused.value)
        eventually(list.found) { it == null }
    }

    @Test
    fun `a time past the end of its recording is silent at the start of its last part, and says so`() {
        val list = list()

        list.cite(timeOf(MediaAnchor.Capture(id(20)), 500_000))

        eventually(list.evidence.heard) { it?.playing == Playing.Paused(Stop.PAST_END) }
        assertEquals("blob:${EvidenceRows.SECOND}", list.state.value.material?.key)
        assertEquals(Place.Time(0), list.state.value.material?.place)
        assertNull(sounds.sounding())
    }

    @Test
    fun `what did not open is told of until something opens, or its card goes`() {
        val cards = cards()
        val gone = Locator.Document(1, "ee".repeat(32))
        cards.cite(gone, CARD)
        cards.refuses(Refused.GONE)

        cards.cite(EvidenceRows.page, CARD)
        cards.shows()
        assertNull(cards.evidence.refused.value)
        assertNull(cards.state.value.refused)

        cards.close()
        cards.cite(gone, CARD)
        cards.refuses(Refused.GONE)
        answered.value = OTHER
        eventually(cards.evidence.refused) { it == null }
        eventually(cards.state) { it == CitedEvidence.State() }
    }

    /** In two panes the list stays beside what plays, and what is pressed there does not take the rows from it. */
    @Test
    fun `a recording goes on into its next part after other evidence did not open`() {
        val list = list()
        list.cite(timeOf(MediaAnchor.Capture(id(20)), 5_000))
        list.sounds()

        list.cite(Locator.Document(1, "ee".repeat(32)))
        list.refuses(Refused.GONE)
        assertEquals(EvidenceRows.FIRST, sounds.sounding()!!.file.name)
        sounds.sounding()!!.end()

        eventually(list.state) { it.material?.key == "blob:${EvidenceRows.SECOND}" }
        list.sounds()
        assertEquals(timeOf(MediaAnchor.Capture(id(20)), 5_000), list.state.value.open?.locator)
        // Nobody pressed anything since.
        assertEquals(Refused.GONE, list.evidence.refused.value)
    }

    /**
     * The same as above in the order that lost the rows (#267): as the evidence is refused, rows without the recording come
     * if they are asked for, and the next ones only after its part ended.
     */
    @Test
    fun `a recording goes on though its part ends right as other evidence is refused`() {
        // Threads enough that the rows come, though one waits for them and holds the lock.
        val list = rig.cited(store.scope(Dispatchers.IO))
        list.cite(PLAYED)
        list.sounds()
        // Unconfined, so it runs within the refusal, before what follows it.
        store.scope().launch {
            list.evidence.refused.first { it != null }
            list.losesRows()
            reads.hold()
        }

        list.cite(Locator.Document(1, "ee".repeat(32)))
        eventually(list.state) { it.refused != null }
        sounds.sounding()!!.end()
        assertNotEquals(Playing.Paused(Stop.GAP), list.evidence.heard.value?.playing)

        eventually(list.state) { it.material?.key == "blob:${EvidenceRows.SECOND}" }
        reads.release()
        list.sounds(EvidenceRows.SECOND)
        assertEquals(PLAYED, list.state.value.open?.locator)
    }

    /** The page is taken for open before its file's name is read, and the recording sounds until then (#267). */
    @Test
    fun `a recording goes on while a page pressed is still being named, and the page opens then`() {
        val (list, named) = naming()
        list.losesRows()
        sounds.sounding()!!.end()
        assertNotEquals(Playing.Paused(Stop.GAP), list.evidence.heard.value?.playing)

        eventually(list.state) { it.material?.key == "blob:${EvidenceRows.SECOND}" }
        list.sounds(EvidenceRows.SECOND)
        named.countDown()
        assertEquals(EvidenceRows.PDF, list.shows { it.file.name == EvidenceRows.PDF }.file.name)
        assertNull(sounds.sounding())
    }

    /** What is pressed last wins (#267). */
    @Test
    fun `a part gone to as a page is being named stays`() = givesUpThePage {
        evidence.goTo(70_000)
        sounds(EvidenceRows.SECOND)
    }

    @Test
    fun `a place gone to that no part has, as a page is being named, stays told of`() = givesUpThePage {
        evidence.goTo(-1)
        eventually(evidence.heard) { it?.playing == Playing.Paused(Stop.ABSENT) }
    }

    @Test
    fun `a place in the part that sounds, gone to as a page is being named, stays`() = givesUpThePage { evidence.seek(9_000) }

    @Test
    fun `a line of the transcript pressed as a page is being named stays`() = givesUpThePage { evidence.playFrom(9_000) }

    @Test
    fun `a recording set to play again as a page is being named stays`() = givesUpThePage {
        evidence.pause()
        evidence.play()
    }

    @Test
    fun `another time cited of what sounds as a page is being named stays`() = givesUpThePage(timeOf(MediaAnchor.Capture(id(20)), 9_000)) {
        cite(timeOf(MediaAnchor.Capture(id(20)), 9_000))
        eventually(state) { it.asked == null && it.open?.locator != EvidenceRows.page }
    }

    /** What was open before the page given up is open again, so that its rows are read from then on (#267). */
    @Test
    fun `a recording set to play again as a page is being named goes on after other evidence is refused`() {
        val (list, named) = naming(EvidenceRows.time) {
            rig.sounds.sounding()!!.end()
            eventually(evidence.heard) { it?.playing == Playing.Paused(Stop.END) }
        }
        list.evidence.play()
        list.sounds(EvidenceRows.FIRST)
        named.countDown()

        list.cite(Locator.Document(1, "ee".repeat(32)))
        eventually(list.state) { it.refused != null }
        list.losesRows(EvidenceRows.time)
        sounds.sounding()!!.end()
        assertNotEquals(Playing.Paused(Stop.GAP), list.evidence.heard.value?.playing)

        list.sounds(EvidenceRows.SECOND)
        assertEquals(EvidenceRows.time, list.state.value.open?.locator)
    }

    /** Decision 10. */
    @Test
    fun `one sounds of the Inbox, the cards and a lecture, and none while the phone records`() {
        val player = rig.onePlayer(store.scope(Dispatchers.Default))
        val list = rig.cited(store.scope(Dispatchers.Default), player)
        val cards = rig.cited(store.scope(Dispatchers.Default), player, { answered.value }, answered)

        list.cite(EvidenceRows.time)
        list.sounds()
        cards.cite(EvidenceRows.time, CARD)
        cards.sounds()
        eventually(list.evidence.heard) { it?.playing == Playing.Paused(Stop.AWAY) }
        assertTrue(sounds.sounding() != null)

        cards.hush()
        eventually(cards.evidence.heard) { it?.playing == Playing.Paused(Stop.AWAY) }
        assertNull(sounds.sounding())
        assertEquals(Place.Time(10_000), cards.state.value.material?.place)

        rig.recording.value = true
        for ((where, under) in listOf(list to CitedEvidence.ALWAYS, cards to CARD)) {
            where.close()
            where.cite(EvidenceRows.time, under)
            eventually(where.evidence.heard) { it?.playing == Playing.Paused(Stop.RECORDING) }
            assertNull(sounds.sounding())
        }
    }

    @Test
    fun `a recording and a file the Hub purged close, and say so`() {
        val list = list()
        list.cite(EvidenceRows.time)
        list.sounds()

        store.db.cache().remove("attachment", id(22))
        eventually(list.evidence.material) { it?.step == Step.Purged }
        eventually(list.evidence.heard) { it == null }

        list.cite(EvidenceRows.file)
        list.shows()
        store.db.cache().remove("attachment", id(31))
        eventually(list.evidence.material) { it?.step == Step.Purged }
    }

    @Test
    fun `a move to another Hub closes what is open and what was refused, and calls none of it gone`() {
        val list = list()
        for (cited in listOf(EvidenceRows.time, EvidenceRows.page, Locator.Document(1, "ee".repeat(32)))) {
            list.cite(cited)
            eventually(list.state) { it.material != null && it.open?.locator == cited || it.refused != null }

            rig.moves.value++

            eventually(list.state) { it == CitedEvidence.State() }
            eventually(list.evidence.material) { it == null }
            assertNull(list.evidence.refused.value)
        }
        assertNull(sounds.sounding())
    }

    /** The name is read off the main thread, and its answer comes to a screen that went on. */
    @Test
    fun `evidence closed as it is looked up or fetched does not open`() {
        val list = list()
        val go = CompletableDeferred<Unit>()
        rig.on(EvidenceRows.PDF) {
            flow {
                go.await()
                emit(Opened.Ready(folder.root.resolve(EvidenceRows.PDF)))
            }
        }
        val steps = ConcurrentLinkedQueue<Step>()
        store.scope().launch { list.evidence.material.collect { it?.let { session -> steps += session.step } } }

        list.cite(EvidenceRows.page)
        list.close()
        list.cite(EvidenceRows.page)
        eventually(list.evidence.material) { it != null }
        list.close()
        go.complete(Unit)

        shortly()
        assertNull(list.evidence.material.value)
        assertEquals(CitedEvidence.State(), list.state.value)
        assertTrue(steps.none { it is Step.Showing })
    }

    /** Runs the store's queries, and those given while it holds only once released. */
    private class Reads : Executor {
        private val threads = Executors.newCachedThreadPool()
        private val waiting = ArrayDeque<Runnable>()
        private var holds = false

        @Synchronized
        override fun execute(query: Runnable) {
            if (holds) waiting += query else threads.execute(query)
        }

        @Synchronized
        fun hold() {
            holds = true
        }

        @Synchronized
        fun release() {
            holds = false
            while (waiting.isNotEmpty()) threads.execute(waiting.removeFirst())
        }

        fun close() = threads.shutdown()
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val CARD = "round/card"
        const val OTHER = "round/other"
        val PLAYED = timeOf(MediaAnchor.Capture(id(20)), 5_000)
        val TARGET: Uri = Uri.parse("content://campuslife.test/documents/saved")
        val EVERY = listOf(EvidenceRows.page, EvidenceRows.slide, EvidenceRows.time, EvidenceRows.photo, EvidenceRows.file)
    }
}
