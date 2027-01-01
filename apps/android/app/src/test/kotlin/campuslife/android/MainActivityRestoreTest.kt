package campuslife.android

import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.agenda.ItemCreate
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.data.CachedRow
import campuslife.android.data.lose
import campuslife.android.lectures.Drawing
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.ui.AgendaModel
import campuslife.android.ui.CardsModel
import campuslife.android.ui.CitedEvidence
import campuslife.android.ui.InboxModel
import campuslife.android.ui.LecturesModel
import campuslife.android.ui.lectureOf
import campuslife.android.ui.materialOf
import campuslife.android.ui.toBundle
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        inbox.type(capture) { InboxModel.Make("3주차 판서", "task") }
        val saved = first.stopped()
        inbox.makeItem(capture)
        runBlocking { withTimeout(TIMEOUT) { inbox.begun.first { it == InboxModel.Begun() } } }

        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        assertEquals(InboxModel.Begun(), inbox.begun.value)
        again.pause().stop().destroy()
    }

    /** The press and the leaving come together, and the process goes once the store has the Item. */
    @Test
    fun `what was being stored as the state was saved is not begun again once it is stored`() {
        cached(HubRows.capture(2, "칠판 사진"))
        val inbox = app.graph.inbox
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        inbox.type(HubRows.id(2)) { InboxModel.Make("3주차 판서", "task") }
        lateinit var saved: Bundle
        app.graph.db.whileBusy {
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

    /** An Item the store never took is as it was typed, to be made again. */
    @Test
    fun `what was being stored as the process ended, and was not, comes back as typed`() {
        val capture = HubRows.capture(2, "칠판 사진")
        cached(capture)
        val inbox = app.graph.inbox
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        inbox.type(capture.id) { InboxModel.Make("3주차 판서", "task") }
        val typed = inbox.begun.value
        lateinit var saved: Bundle
        app.graph.db.whileBusy {
            inbox.makeItem(capture.id)
            saved = first.stopped()
        }
        runBlocking { withTimeout(TIMEOUT) { inbox.begun.first { it == InboxModel.Begun() } } }
        // As if the process had gone before the store took it.
        runBlocking(Dispatchers.IO) { app.graph.db.lose() }
        cached(capture)

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        runBlocking { withTimeout(TIMEOUT) { app.graph.inbox.shown.first { it != null } } }
        assertEquals(typed, app.graph.inbox.begun.value)
        again.pause().stop().destroy()
    }

    /** The system makes the activity again from what it saved, and then hands it the notification's intent. */
    @Test
    fun `a notification after the process is gone opens what it names, and what was typed is there`() {
        cached(HubRows.capture(5, "칠판 사진"))
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        app.graph.inbox.type(OTHER) { InboxModel.Make("3주차 판서", "task") }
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
        for (row in listOf(HubRows.capture(5, "칠판 사진"), HubRows.capture(4, "공고"))) cached(row)
        val inbox = app.graph.inbox
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        inbox.type(OTHER) { InboxModel.Make("3주차 판서", "task") }
        inbox.type(ITEM) { InboxModel.Make("장학금 신청") }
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

        live.type(OTHER) { InboxModel.Make("4주차 판서", "task") }
        val since = live.begun.value
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(kept).pause().stop().destroy()
        assertEquals(since, live.begun.value)
    }

    /** The form of a new Item was left for an Item beside it, whose own is open (#15 decision 15): both are half written. */
    @Test
    fun `the forms half written on the 할 일 tab come back after the process is gone, each over its Item`() {
        cached(HubRows.task(4, "보고서"))
        val agenda = app.graph.agenda
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        agenda.creator.start()
        agenda.creator.type { it.copy(kind = ItemKind.EXAM, title = "중간고사", body = "1~6장", courseId = OTHER, date = "2026-04-20", endTime = "11:15") }
        agenda.creator.typeReminder("2026-04-19", "08:00")
        agenda.creator.addReminder()
        agenda.creator.typeReminder("2026-04-20", "")
        val new = agenda.creator.form.value
        first.get().openItem(HubRows.id(4))
        agenda.creator.change(runBlocking { withTimeout(TIMEOUT) { agenda.items.first { it != null } } }!!.single { it.id == HubRows.id(4) })
        agenda.creator.type { it.copy(title = "고친 보고서") }
        val saved = first.stopped()

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        val after = app.graph.agenda

        val changed = runBlocking { withTimeout(TIMEOUT) { after.creator.form.first { it != null } } }
        assertEquals(listOf(HubRows.id(4), "고친 보고서"), listOf(changed?.of?.id, changed?.draft?.title))
        assertEquals(HubRows.id(4), after.openItem.value)
        after.creator.start()
        assertEquals(new?.draft to new?.reminder, after.creator.form.value?.run { draft to reminder })
        again.pause().stop().destroy()
    }

    /** Typed, and then a lecture looked up. */
    @Test
    fun `what is typed on an Item is there after another destination, a fold and the death of the process`() {
        cached(HubRows.task(4, "보고서"))
        val agenda = app.graph.agenda
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        first.get().openItem(HubRows.id(4))
        val item = runBlocking { withTimeout(TIMEOUT) { agenda.items.first { it != null } } }!!.single()
        agenda.editor.startDue(item)
        agenda.editor.typeDue("2026-03-07", "19:00")
        agenda.editor.moveRemindersWithDue(false)
        agenda.editor.typeReminder(item.id, "2026-03-06", "08")
        agenda.creator.change(item)
        agenda.creator.type { it.copy(body = "길게 적은 본문") }
        fun said(of: AgendaModel) = listOf(
            of.openItem.value, of.creator.form.value?.draft?.body, of.editor.due.value?.run { listOf(date, time, moveReminders) }, of.editor.reminder.value,
        )
        val typed = said(agenda)
        first.get().takePhoto()
        Robolectric.flushForegroundThreadScheduler()
        assertEquals(typed, said(agenda))
        first.recreate()
        assertEquals(typed, said(agenda))
        val saved = first.stopped()

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        val after = app.graph.agenda
        runBlocking { withTimeout(TIMEOUT) { after.creator.form.first { it != null }; after.editor.due.first { it != null } } }

        assertEquals(MainActivity.Destination.CAPTURE, again.get().shown)
        assertEquals(typed, said(after))
        again.pause().stop().destroy()
    }

    @Test
    fun `a name half typed comes back after the process is gone, over whatever shows`() {
        cached(HubRows.lecture(1, "강의 3", course = 5))
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        app.graph.renaming.lecture(HubRows.id(1))
        runBlocking { withTimeout(TIMEOUT) { app.graph.renaming.asked.first { it != null } } }
        app.graph.renaming.type("트리 순")
        val saved = first.stopped()

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        assertEquals("트리 순", runBlocking { withTimeout(TIMEOUT) { app.graph.renaming.asked.first { it != null } } }?.typed)
        again.pause().stop().destroy()
    }

    @Test
    fun `a card half made for a lecture comes back after the process is gone`() {
        cached(HubRows.lecture(1, "트리", course = 5))
        val writer = app.graph.cards.writer
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        writer.start(ItemCreate.CARD.copy(courseId = HubRows.id(5), lecture = ItemCreate.OfLecture(HubRows.id(1), "트리")))
        writer.type { it.copy(title = "루트란?", body = "부모가 없는 노드") }
        val typed = writer.form.value?.draft
        val saved = first.stopped()

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        assertEquals(typed, runBlocking { withTimeout(TIMEOUT) { app.graph.cards.writer.form.first { it != null } } }?.draft)
        again.pause().stop().destroy()
    }

    /** It may be taken out again within its thirty days. */
    @Test
    fun `a card half made for a lecture in the trash comes back after the process is gone`() {
        cached(HubRows.lecture(1, "트리", course = 5, deleted = true))
        val writer = app.graph.cards.writer
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        writer.start(ItemCreate.CARD.copy(courseId = HubRows.id(5), lecture = ItemCreate.OfLecture(HubRows.id(1), "트리")))
        writer.type { it.copy(title = "루트란?", body = "부모가 없는 노드") }
        val typed = writer.form.value?.draft
        val saved = first.stopped()

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        assertEquals(typed, runBlocking { withTimeout(TIMEOUT) { app.graph.cards.writer.form.first { it != null } } }?.draft)
        again.pause().stop().destroy()
    }

    /** What a card says is the deck's: a state saved as the card was reviewed would keep it once the card is deleted for good. */
    @Test
    fun `a review put away saves nothing of what its card says`() {
        cached(HubRows.flashcard(1, "스택은?"))
        val cards = app.graph.cards
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        runBlocking {
            val screen = launch(start = CoroutineStart.UNDISPATCHED) { cards.deck.collect {} }
            withTimeout(TIMEOUT) { cards.deck.first { it != null } }
            screen.cancel()
        }
        cards.start(course = null, every = false)
        val saved = first.stopped()

        val parcel = Parcel.obtain().apply { writeBundle(saved) }
        val bytes = parcel.marshall()
        parcel.recycle()
        assertEquals(HubRows.id(1), cards.state.value.round?.card)
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE)) assertFalse("스택은?" in String(bytes, charset) + String(bytes.copyOfRange(2, bytes.size), charset))
    }

    /** Else the same Items would be made a second time. */
    @Test
    fun `a form being stored as the state was saved does not come back`() {
        val creator = app.graph.agenda.creator
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        creator.start()
        creator.type { it.copy(title = "보고서") }
        lateinit var saved: Bundle
        app.graph.db.whileBusy {
            creator.save()
            saved = first.stopped()
        }

        startProcessAgain()
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)

        assertNull(app.graph.agenda.creator.form.value)
        again.pause().stop().destroy()
    }

    /** A state too long ends the app as it is put away. */
    @Test
    fun `a form that says more than the system keeps is left out of what it saves`() {
        val agenda = app.graph.agenda
        agenda.creator.start()
        agenda.creator.type { it.copy(title = "보고서", body = "가".repeat(100_001)) }
        assertNull(agenda.creator.saved())

        agenda.creator.type { it.copy(body = "가".repeat(1_000)) }
        assertEquals(1, agenda.creator.saved()?.size())
        agenda.leave()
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

    @Test
    fun `what is open on the capture tab and in the settings comes back after the process is gone, and not over a live one`() {
        // What is not here is deleted, and the look as the process begins has its name forgotten.
        cached(HubRows.attachment(31, 30, LectureRows.PDF, "file", LectureRows.FILE, "application/pdf"))
        File(app.filesDir, "${AppGraph.BLOBS}/${"d1".repeat(32)}").apply { parentFile!!.mkdirs() }.writeText("%PDF-1.7")
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup()
        val taken = OpenMaterial(HubRows.id(31), LectureRows.FILE, Place.Page(6))
        val unnamed = OpenMaterial("d1".repeat(32), "2027-01-01 04.27 d1d1d1d1.pdf", Place.Page(2), drawing = Drawing(setOf(2, 5), Drawing.End(5)))
        for (drawing in listOf(Drawing(setOf(0)), Drawing(setOf(0), Drawing.End(0)), Drawing(ended = Drawing.End(null)))) {
            assertEquals(drawing, materialOf(taken.copy(drawing = drawing).toBundle())?.drawing)
        }
        app.graph.stock.restore(taken.toBundle())
        app.graph.unnamed.restore(unnamed.toBundle())
        val saved = first.stopped()

        startProcessAgain()
        assertEquals(listOf(null, null), listOf(app.graph.stock.open.value, app.graph.unnamed.open.value))
        val again = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        assertEquals(listOf(taken, unnamed), listOf(app.graph.stock.open.value, app.graph.unnamed.open.value))

        val other = taken.copy(place = Place.Page(9))
        app.graph.stock.restore(other.toBundle())
        app.graph.unnamed.restore(other.toBundle())
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved).pause().stop().destroy()
        assertEquals(listOf(other, other), listOf(app.graph.stock.open.value, app.graph.unnamed.open.value))
        again.pause().stop().destroy()
    }

    /** A database begun anew has other rows: the lecture before is not brought back to be called deleted. */
    @Test
    fun `a lecture comes back only over the database it is of, not after a damaged one was moved aside`() {
        runBlocking(Dispatchers.IO) {
            app.graph.owner.identity()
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

        app.graph.db.close()
        assertTrue(File(app.filesDir, AppGraph.STORE).renameTo(File(app.filesDir, "aside")))
        startProcessAgain()
        val anew = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).setup(saved)
        runBlocking { withTimeout(TIMEOUT) { app.graph.lectures.open.first { it == null } } }
        anew.pause().stop().destroy()
    }

    @Test
    fun `a saved name reads back as its tab, and a name this build lacks reads as none`() {
        assertEquals(MainActivity.Destination.AGENDA, MainActivity.destinationNamed("AGENDA"))
        assertNull(MainActivity.destinationNamed("LINK"))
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

    /** Waits for the note of the lecture open, followed as "강의" follows it: another destination shows here. */
    private fun LecturesModel.showsItsNote() = runBlocking {
        val screen = launch(start = CoroutineStart.UNDISPATCHED) { detail.collect {} }
        withTimeout(TIMEOUT) {
            note.first { it?.step is LecturesModel.Text.Shown }
            open.first { it?.note != null }
        }
        screen.cancel()
    }

    /** What the process held goes, and its files stay. */
    private fun startProcessAgain() = ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app)))

    private fun cached(row: CachedRow) = runBlocking(Dispatchers.IO) { app.graph.db.cache().put(row) }

    private companion object {
        const val TIMEOUT = 10_000L
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val OTHER = "00000005-0000-4000-8000-000000000005"
    }
}
