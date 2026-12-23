package campuslife.android

import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.data.CachedRow
import campuslife.android.data.Review
import campuslife.android.data.TransferState
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.ui.CardsModel
import campuslife.android.ui.CitedEvidence
import campuslife.android.ui.InboxModel
import campuslife.android.ui.LecturesModel
import campuslife.android.ui.lectureOf
import campuslife.android.ui.toBundle
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.Locator
import campuslife.wire.Priority
import campuslife.wire.Progress
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.util.ReflectionHelpers

/** The activity made again, as a turned screen or a process the system killed: no compose rule, as ShareActivityTest. */
@RunWith(AndroidJUnit4::class)
class MainActivityRestoreTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    /** The tab is saved by name (#117 경계): a tab added to the row moves no screen a restore shows. */
    @Test
    fun `the tab shown is kept by its name when the screen is made again`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        try {
            controller.get().openItem(ITEM)
            assertEquals(MainActivity.Destination.AGENDA, controller.get().shown)

            controller.recreate()

            assertEquals(MainActivity.Destination.AGENDA, controller.get().shown)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    /** A process the system killed keeps only the saved state: the tab by its name and the Item open by its id. */
    @Test
    fun `the tab by its name and the Item open by its id come back after the process is gone`() {
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        val saved = Bundle()
        try {
            first.get().openItem(ITEM)
            first.pause().stop()
            first.saveInstanceState(saved)
        } finally {
            first.destroy()
        }
        assertEquals("AGENDA", saved.getString("destination"))
        assertEquals(ITEM, saved.getString("open_item"))
        startProcessAgain()
        assertNull(app.graph.agenda.openItem.value)

        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        try {
            assertEquals(MainActivity.Destination.AGENDA, again.get().shown)
            assertEquals(ITEM, app.graph.agenda.openItem.value)
        } finally {
            again.pause().stop().destroy()
        }
    }

    /** Two activities of one process: the one below was stopped before the Item was closed in the one above. */
    @Test
    fun `a screen made again from an older saved state opens no Item closed since`() {
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        first.get().openItem(ITEM)
        val saved = first.stopped()
        app.graph.agenda.close()

        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        assertNull(app.graph.agenda.openItem.value)
        again.pause().stop().destroy()
    }

    @Test
    fun `a screen made again from an older saved state brings back nothing stored since`() {
        val inbox = app.graph.inbox
        val capture = HubRows.id(2)
        cached(HubRows.capture(2, "칠판 사진"))
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        inbox.type(capture) { InboxModel.Make("3주차 판서", "note") }
        val saved = first.stopped()
        inbox.makeItem(capture)
        runBlocking { withTimeout(TIMEOUT) { inbox.begun.first { it == InboxModel.Begun() } } }

        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        assertEquals(InboxModel.Begun(), inbox.begun.value)
        again.pause().stop().destroy()
    }

    /** The press and the leaving come together, and the process goes once the store has both decisions. */
    @Test
    fun `what was being stored as the state was saved is not begun again once it is stored`() {
        cached(HubRows.suggestion(1, "세미나 정리"))
        cached(HubRows.capture(2, "칠판 사진"))
        val inbox = app.graph.inbox
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        inbox.edit(HubRows.id(1), "세미나 정리")
        inbox.change { it.copy(changes = mapOf(Cell.TITLE to CellValue.Text("고친 제목"))) }
        inbox.type(HubRows.id(2)) { InboxModel.Make("3주차 판서", "note") }
        lateinit var saved: Bundle
        app.graph.db.whileBusy {
            inbox.accept(HubRows.id(1))
            inbox.makeItem(HubRows.id(2))
            saved = first.stopped()
        }
        runBlocking { withTimeout(TIMEOUT) { inbox.begun.first { it == InboxModel.Begun() } } }

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        runBlocking { withTimeout(TIMEOUT) { app.graph.inbox.shown.first { it != null } } }
        assertEquals(InboxModel.Begun(), app.graph.inbox.begun.value)
        again.pause().stop().destroy()
    }

    /** A decision the store never took is as it was typed, to be pressed again. */
    @Test
    fun `what was being stored as the process ended, and was not, comes back as typed`() {
        cached(HubRows.suggestion(1, "세미나 정리"))
        val id = HubRows.id(1)
        val inbox = app.graph.inbox
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        inbox.edit(id, "세미나 정리")
        inbox.change { it.copy(changes = mapOf(Cell.TITLE to CellValue.Text("고친 제목"))) }
        val typed = inbox.begun.value
        lateinit var saved: Bundle
        app.graph.db.whileBusy {
            inbox.accept(id)
            saved = first.stopped()
        }
        runBlocking { withTimeout(TIMEOUT) { inbox.begun.first { it == InboxModel.Begun() } } }
        // As if the process had gone before the store took it.
        runBlocking(Dispatchers.IO) { app.graph.db.outbox().run { remove(lastOf("suggestion", id)!!.seq) } }

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        runBlocking { withTimeout(TIMEOUT) { app.graph.inbox.shown.first { it != null } } }
        assertEquals(typed, app.graph.inbox.begun.value)
        again.pause().stop().destroy()
    }

    /** The dismissal came from another device: what was typed never went out. */
    @Test
    fun `an accept that was not stored as the process ended is told, with what was typed, once another device decided its card`() {
        cached(HubRows.suggestion(1, "세미나 정리"))

        assertTold(pressedAndLost())
    }

    /** The Outbox holds a Mutation of this device on the card, and it is not the one that was being stored. */
    @Test
    fun `an accept that was not stored is told, too, when this device's accept before it was refused`() {
        cached(HubRows.suggestion(1, "세미나 정리"))
        val inbox = app.graph.inbox
        inbox.accept(HubRows.id(1))
        runBlocking {
            withTimeout(TIMEOUT) {
                inbox.begun.first { it == InboxModel.Begun() }
                withContext(Dispatchers.IO) { app.graph.db.outbox().run { move(lastOf("suggestion", HubRows.id(1))!!.seq, TransferState.REJECTED.column) } }
                inbox.shown.first { it?.card(HubRows.id(1))?.decision is Review.Decision.Refused }
            }
        }

        assertTold(pressedAndLost())
    }

    /** What was typed on the card as its accept was pressed and the activity left, the accept not stored. */
    private fun pressedAndLost(): Pair<InboxModel.Begun, Bundle> {
        val id = HubRows.id(1)
        val inbox = app.graph.inbox
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        runBlocking { withTimeout(TIMEOUT) { inbox.shown.first { it?.card(id) != null } } }
        inbox.edit(id, "세미나 정리")
        inbox.change { it.copy(changes = mapOf(Cell.TITLE to CellValue.Text("고친 제목"))) }
        val typed = inbox.begun.value
        lateinit var saved: Bundle
        app.graph.db.whileBusy {
            inbox.accept(id)
            saved = first.stopped()
        }
        runBlocking { withTimeout(TIMEOUT) { inbox.begun.first { it == InboxModel.Begun() } } }
        // As if the process had gone before the store took it.
        runBlocking(Dispatchers.IO) { app.graph.db.outbox().run { remove(lastOf("suggestion", id)!!.seq) } }
        return typed to saved
    }

    private fun assertTold(lost: Pair<InboxModel.Begun, Bundle>) {
        val (typed, saved) = lost
        cached(HubRows.suggestion(1, "세미나 정리", state = "dismissed", rev = 2))

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        runBlocking { withTimeout(TIMEOUT) { app.graph.inbox.shown.first { it != null } } }
        assertEquals(typed.edits, app.graph.inbox.begun.value.edits)
        again.pause().stop().destroy()
    }

    /** The system makes the activity again from what it saved, and then hands it the notification's intent. */
    @Test
    fun `a notification after the process is gone opens what it names, and what was typed is there`() {
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        app.graph.inbox.type(OTHER) { InboxModel.Make("3주차 판서", "note") }
        val typed = app.graph.inbox.begun.value
        val saved = first.stopped()

        startProcessAgain()
        val reminder = Intent(app, MainActivity::class.java)
            .setAction(AlarmScheduler.ACTION_SHOW_ITEM)
            .putExtra(AlarmScheduler.EXTRA_ITEM_ID, ITEM)
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved).newIntent(reminder)

        assertEquals(MainActivity.Destination.AGENDA, again.get().shown)
        assertEquals(ITEM, app.graph.agenda.openItem.value)
        assertEquals(typed, app.graph.inbox.begun.value)
        again.pause().stop().destroy()
    }

    /** What was typed on the Inbox is the model's too, and goes with the process unless the activity saves it. */
    @Test
    fun `what was being typed on the Inbox comes back after the process is gone, and not over what a live one holds`() {
        val inbox = app.graph.inbox
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        inbox.edit(OTHER, "장학금")
        inbox.change { it.copy(changes = mapOf(Cell.DUE_TEXT to CellValue.Text("3월 말"))) }
        inbox.edit(ITEM, "세미나")
        val typed = mapOf(
            Cell.TITLE to CellValue.Text("고친 제목"),
            Cell.ALL_DAY to CellValue.Flag(false),
            Cell.STARTS_AT to CellValue.When(LocalDate.of(2026, 3, 9), LocalTime.of(10, 0)),
            Cell.BODY to CellValue.Empty,
            Cell.PROGRESS to CellValue.OfProgress(Progress.IN_PROGRESS),
            Cell.PRIORITY to CellValue.OfPriority(Priority.HIGH),
        )
        inbox.change { it.copy(changes = typed, ownCategory = true) }
        inbox.type(OTHER) { InboxModel.Make("3주차 판서", "note") }
        inbox.decideAgain(OTHER)
        val before = inbox.begun.value
        val saved = first.stopped()
        // As the system keeps it, by its bytes.
        val parcel = Parcel.obtain()
        saved.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        val kept = Bundle.CREATOR.createFromParcel(parcel)

        startProcessAgain()
        val live = app.graph.inbox
        assertEquals(InboxModel.Begun(), live.begun.value)
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(kept)
        assertEquals(before, live.begun.value)
        again.pause().stop().destroy()

        live.close()
        val since = live.begun.value
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(kept).pause().stop().destroy()
        assertEquals(since, live.begun.value)
    }

    /** A phone call in the middle of forty cards: the card asked about is there, turned as it was. */
    @Test
    fun `a review going on comes back after the process is gone, and not over the one a live process holds`() {
        cached(HubRows.flashcard(1, "스택은?"))
        cached(HubRows.flashcard(2, "큐는?"))
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        runBlocking { withTimeout(TIMEOUT) { app.graph.cards.deck.first { it?.due?.size == 2 } } }
        app.graph.cards.start(null, every = false)
        app.graph.cards.reveal(HubRows.id(1))
        val before = app.graph.cards.state.value
        assertEquals(HubRows.id(1) to true, before.round?.let { it.card to it.revealed })
        val saved = first.stopped()

        startProcessAgain()
        assertEquals(CardsModel.State(), app.graph.cards.state.value)
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        assertEquals(before, app.graph.cards.state.value)
        again.pause().stop().destroy()

        app.graph.cards.close()
        val since = app.graph.cards.state.value
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved).pause().stop().destroy()
        assertEquals(since, app.graph.cards.state.value)
    }

    /** #236 decision 8: the card and what was typed come back, and the evidence does not. */
    @Test
    fun `evidence open over a review is closed after the process is gone, and shows on no card not turned`() {
        cached(HubRows.flashcard(1, "스택은?"))
        cached(HubRows.attachment(31, 30, "a3".repeat(32), "file", "과제.pdf", "application/pdf"))
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        runBlocking { withTimeout(TIMEOUT) { app.graph.cards.deck.first { it?.due?.size == 1 } } }
        app.graph.cards.start(null, every = false)
        app.graph.cards.reveal(HubRows.id(1))
        val answered = app.graph.cards.state.value.answered!!
        val page = Locator.PdfPage(1, "a3".repeat(32), 7)
        app.graph.cardCitations.cite(page, answered)
        app.graph.citations.cite(page)
        for (cited in listOf(app.graph.cardCitations, app.graph.citations)) runBlocking { withTimeout(TIMEOUT) { cited.state.first { it.material != null } } }
        val saved = first.stopped()

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        assertEquals(answered, app.graph.cards.state.value.answered)
        for (cited in listOf(app.graph.cardCitations, app.graph.citations)) {
            assertEquals(CitedEvidence.State(), cited.state.value)
            assertNull(cited.evidence.material.value)
        }
        again.pause().stop().destroy()
    }

    /** #179 decision 8: the lecture, the version of the note, the material and its place, at rest. */
    @Test
    fun `the lecture being read comes back after the process is gone, and not over the one a live process holds`() {
        runBlocking(Dispatchers.IO) { LectureRows.put(app) }
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        val open = OpenLecture(
            HubRows.id(1),
            LectureRows.TITLE,
            NoteVersion(HubRows.id(41), LectureRows.NOTE, Instant.parse("2026-03-02T05:00:00Z")),
            OpenMaterial(HubRows.id(31), LectureRows.FILE, Place.Page(6)),
        )
        for (lecture in listOf(open, open.copy(material = OpenMaterial("blob:${"d1".repeat(32)}", null, Place.Slide("d1".repeat(32), 7))), open.copy(note = null, material = null))) {
            app.graph.lectures.restore(lecture)
            assertEquals(lecture, lectureOf(lecture.toBundle()))
        }
        app.graph.lectures.restore(open)
        val saved = first.stopped()

        startProcessAgain()
        assertNull(app.graph.lectures.open.value)
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        assertEquals(open, app.graph.lectures.open.value)
        again.pause().stop().destroy()

        app.graph.lectures.leave()
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved).pause().stop().destroy()
        assertNull(app.graph.lectures.open.value)
    }

    /** The other Hub has other lectures: the one before is not brought back to be called gone. */
    @Test
    fun `a lecture comes back only to the Hub it is of, one moved to before the process ended or after`() {
        runBlocking(Dispatchers.IO) {
            app.graph.store.knowHub(HUB, EPOCH)
            LectureRows.put(app)
        }
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        val lectures = app.graph.lectures
        runBlocking { withTimeout(TIMEOUT) { lectures.open(lectures.list.first { it?.courses?.isNotEmpty() == true }!!.courses.single().lectures.single()) } }
        lectures.showsItsNote()
        val open = lectures.open.value
        val saved = first.stopped()

        startProcessAgain()
        val same = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        app.graph.lectures.showsItsNote()
        assertEquals(open, app.graph.lectures.open.value)
        same.pause().stop().destroy()

        runBlocking(Dispatchers.IO) { app.graph.store.changeHub() }
        for (known in listOf(false, true)) {
            if (known) runBlocking(Dispatchers.IO) { app.graph.store.knowHub(OTHER_HUB, EPOCH) }
            startProcessAgain()
            val other = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
            runBlocking { withTimeout(TIMEOUT) { app.graph.lectures.open.first { it == null } } }
            other.pause().stop().destroy()
        }
    }

    @Test
    fun `a saved name reads back as its tab, and a name this build lacks reads as none`() {
        assertEquals(MainActivity.Destination.AGENDA, MainActivity.destinationNamed("AGENDA"))
        assertEquals(MainActivity.Destination.LINK, MainActivity.destinationNamed("LINK"))
        // An index, as the build before #117 saved, is no name.
        assertNull(MainActivity.destinationNamed("5"))
        assertNull(MainActivity.destinationNamed("agenda"))
    }

    /** Stops the activity and ends it, and gives what the system saved of it as it stopped. */
    private fun ActivityController<MainActivity>.stopped(): Bundle = Bundle().also {
        pause().stop()
        saveInstanceState(it)
        destroy()
    }

    /** What the process held goes, and its files stay. */
    /** Waits for the note of the lecture open, followed as "강의" follows it: another destination shows here. */
    private fun LecturesModel.showsItsNote() = runBlocking {
        val screen = launch(start = CoroutineStart.UNDISPATCHED) { detail.collect {} }
        withTimeout(TIMEOUT) {
            note.first { it?.step is LecturesModel.Text.Shown }
            open.first { it?.note != null }
        }
        screen.cancel()
    }

    private fun startProcessAgain() = ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app)))

    private fun cached(row: CachedRow) = runBlocking(Dispatchers.IO) { app.graph.db.cache().put(row) }

    private companion object {
        const val TIMEOUT = 10_000L
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val OTHER = "00000005-0000-4000-8000-000000000005"
        const val HUB = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val OTHER_HUB = "c56a4180-65aa-42ec-a945-5fd21dec0539"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
    }
}
