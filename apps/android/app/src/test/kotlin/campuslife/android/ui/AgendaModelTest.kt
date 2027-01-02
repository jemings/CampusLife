package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.agenda.AgendaList
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.EntityRef
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.hold
import campuslife.wire.MutableEntity
import campuslife.wire.Patch
import campuslife.wire.Progress
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The "할 일" tab's model (#117 decisions 3–5): the check, its `seen`, 되돌리기, and what a conflict leaves. */
@RunWith(AndroidJUnit4::class)
class AgendaModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Wednesday 2026-03-04 10:00 in Seoul. */
    private val clock = Clock.fixed(Instant.parse("2026-03-04T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var store: ModelStore
    private val db: CampusLifeDatabase get() = store.db
    private lateinit var model: AgendaModel

    /** What the model's scope did not catch: a crash of the app, which has no handler there. */
    private val uncaught = ConcurrentLinkedQueue<Throwable>()

    @Before
    fun open() {
        store = ModelStore(
            Room.databaseBuilder(context, CampusLifeDatabase::class.java, File(folder.root, "store.db").path).allowMainThreadQueries().build(),
        )
        model = AgendaModel(UserData(db), clock, store.scope(context = CoroutineExceptionHandler { _, thrown -> uncaught += thrown }))
    }

    @After
    fun close() = store.close()

    @Test
    fun `a check writes completed over the progress the row showed, and shows checked`() {
        pull(task(TASK, "보고서", "in_progress"))

        model.check(row(TASK))

        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("in_progress")), JsonPrimitive("completed"))), sentPatch().set)
        assertEquals(Progress.COMPLETED, rowWhen(TASK) { it.checked }.progress)
    }

    /** D18: the check's `seen` is what the row showed the user, so a value that arrived since shows as a conflict. */
    @Test
    fun `a check sends as seen the progress the row showed, not one that arrived after it was drawn`() {
        pull(task(TASK, "보고서", "planned"))
        val drawn = row(TASK)
        pull(task(TASK, "보고서", "blocked"))
        rowWhen(TASK) { it.progress == Progress.BLOCKED }

        model.check(drawn)

        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("planned")), JsonPrimitive("completed"))), sentPatch().set)
    }

    @Test
    fun `되돌리기 right after a check puts back the progress shown, over the completed it wrote`() {
        pull(task(TASK, "보고서", "in_progress"))
        model.check(row(TASK))
        rowWhen(TASK) { it.checked }

        model.undo()

        val sent = sentPatches()
        assertEquals(2, sent.size)
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("completed")), JsonPrimitive("in_progress"))), sent.last().set)
        assertEquals(Progress.IN_PROGRESS, rowWhen(TASK) { !it.checked }.progress)
        assertNull(model.lastCheck.value)
    }

    @Test
    fun `되돌리기 of an assignment that had no progress takes the progress away again`() {
        pull(item(ASSIGNMENT, "과제", "assignment", """{"course_id":"$COURSE"}""", due = "\"2026-03-05T01:00:00.000Z\""))
        model.check(row(ASSIGNMENT))
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonNull), JsonPrimitive("completed"))), sentPatch().set)
        rowWhen(ASSIGNMENT) { it.checked }

        model.undo()

        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("completed")), JsonNull)), sentPatches().last().set)
        assertEquals(JsonNull as JsonElement, rowWhen(ASSIGNMENT) { !it.checked }.shownProgress)
    }

    @Test
    fun `unchecking later sends planned over completed and leaves nothing to take back`() {
        pull(task(TASK, "보고서", "completed"))

        model.uncheck(row(TASK))

        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("completed")), JsonPrimitive("planned"))), sentPatch().set)
        assertEquals(Progress.PLANNED, rowWhen(TASK) { !it.checked }.progress)
        assertNull(model.lastCheck.value)
        model.undo()
        assertEquals(1, sentPatches().size)
    }

    @Test
    fun `a cancelled row, a kind without progress and a row already checked take no check`() {
        pull(
            task(TASK, "취소한 일", "cancelled"),
            item(EXAM, "중간고사", "exam", """{"course_id":"$COURSE"}""", due = "\"2026-03-05T01:00:00.000Z\""),
            task(DONE, "끝낸 일", "completed"),
        )
        listWhen { it.rows.size == 3 }

        model.check(row(TASK))
        model.check(row(EXAM))
        model.check(row(DONE))
        model.uncheck(row(TASK))

        assertEquals(0, db.outbox().all().size)
        assertNull(model.lastCheck.value)
    }

    @Test
    fun `a check another device's value wins over shows that value and the conflict line, and one that wins neither`() {
        pull(task(TASK, "보고서", "planned"), task(OTHER, "읽기", "planned"))

        checkLost()
        model.check(row(OTHER))

        val lost = rowWhen(TASK) { it.conflicted }
        assertEquals(Progress.BLOCKED to false, lost.progress to lost.checked)
        assertFalse(rowWhen(OTHER) { it.checked }.conflicted)
        assertEquals(setOf(TASK), runBlocking { withTimeout(TIMEOUT) { model.conflicted.first { it.isNotEmpty() } } })
    }

    @Test
    fun `the Item open is the model's, by id, and closing it shows the list`() {
        assertNull(model.openItem.value)

        model.open(TASK)
        assertEquals(TASK, model.openItem.value)

        model.close()
        assertNull(model.openItem.value)
    }

    @Test
    fun `today is the injected clock's day in Seoul`() {
        pull(task(TASK, "자정 전", "planned", due = "\"2026-03-04T14:59:59.999Z\""), task(OTHER, "자정", "planned", due = "\"2026-03-04T15:00:00.000Z\""))
        val late = AgendaModel(UserData(db), Clock.fixed(Instant.parse("2026-03-04T15:00:00Z"), ZoneOffset.UTC), store.scope())

        val now = listWhen { it.rows.size == 2 }
        val then = runBlocking { withTimeout(TIMEOUT) { late.list.filterNotNull().first { it.rows.size == 2 } } }

        assertEquals(listOf(AgendaList.Bucket.TODAY, AgendaList.Bucket.THIS_WEEK), listOf(TASK, OTHER).map { bucketOf(now, it) })
        assertEquals(listOf(AgendaList.Bucket.PAST, AgendaList.Bucket.TODAY), listOf(TASK, OTHER).map { bucketOf(then, it) })
    }

    /** #117 review: one model across Seoul midnight buckets the list anew with no data change. */
    @Test
    fun `the same model buckets the list anew at Seoul midnight, with nothing else changed`() {
        pull(task(TASK, "오늘 23:59", "planned", due = "\"2026-03-04T14:59:00.000Z\""), task(OTHER, "내일", "planned", due = "\"2026-03-05T01:00:00.000Z\""))
        val time = TestCoroutineScheduler()
        val clock = TestClock { Instant.parse("2026-03-04T14:58:00Z").plusMillis(time.currentTime) }
        val live = AgendaModel(UserData(db), clock, store.scope(UnconfinedTestDispatcher(time)))
        val before = runBlocking { withTimeout(TIMEOUT) { live.list.filterNotNull().first { it.rows.size == 2 } } }
        assertEquals(listOf(AgendaList.Bucket.TODAY, AgendaList.Bucket.THIS_WEEK), listOf(TASK, OTHER).map { bucketOf(before, it) })

        time.advanceTimeBy(119_000)
        time.runCurrent()
        assertEquals(before, live.list.value)
        time.advanceTimeBy(2_000)
        time.runCurrent()

        val after = runBlocking { withTimeout(TIMEOUT) { live.list.filterNotNull().first { it != before } } }
        assertEquals(listOf(AgendaList.Bucket.PAST, AgendaList.Bucket.TODAY), listOf(TASK, OTHER).map { bucketOf(after, it) })
    }

    /** A phone asleep runs the midnight timer late: the screen looked at again reads the day from the clock. */
    @Test
    fun `looking at the tab again reads the day from the clock, though no timer ran`() {
        pull(task(TASK, "오늘 23:59", "planned", due = "\"2026-03-04T14:59:00.000Z\""))
        var now = Instant.parse("2026-03-04T14:58:00Z")
        val live = AgendaModel(UserData(db), TestClock { now }, store.scope())
        val before = runBlocking { withTimeout(TIMEOUT) { live.list.filterNotNull().first { it.rows.size == 1 } } }
        assertEquals(AgendaList.Bucket.TODAY, bucketOf(before, TASK))

        now = Instant.parse("2026-03-05T00:00:00Z")
        live.lookAgain()

        val after = runBlocking { withTimeout(TIMEOUT) { live.list.filterNotNull().first { it != before } } }
        assertEquals(AgendaList.Bucket.PAST, bucketOf(after, TASK))
    }

    @Test
    fun `되돌리기 lasts a while after the check, and goes with the tab or the next check`() {
        pull(task(TASK, "보고서", "planned"), task(OTHER, "읽기", "planned"))
        val time = TestCoroutineScheduler()
        val clock = TestClock { Instant.parse("2026-03-04T01:00:00Z").plusMillis(time.currentTime) }
        val live = AgendaModel(UserData(db), clock, store.scope(UnconfinedTestDispatcher(time)))
        fun row(id: String) = runBlocking { withTimeout(TIMEOUT) { live.list.filterNotNull().first { l -> l.rows.any { it.itemId == id } } } }
            .rows.single { it.itemId == id }

        live.check(row(TASK))
        time.advanceTimeBy(AgendaModel.UNDO_FOR.toMillis() - 1)
        time.runCurrent()
        assertEquals(TASK, live.lastCheck.value?.itemId)
        time.advanceTimeBy(2)
        time.runCurrent()
        assertNull(live.lastCheck.value)

        live.check(row(OTHER))
        assertEquals(OTHER, live.lastCheck.value?.itemId)
        live.forgetUndo()
        assertNull(live.lastCheck.value)
    }

    /** Both told at once, the list would go to the line of "되돌리기", which goes, and leave the other out of sight (AgendaWindowsTest). */
    @Test
    fun `되돌리기 of a check the store fails is gone before the failure is told of`() {
        pull(task(TASK, "보고서", "in_progress"))
        val live = AgendaModel(UserData(db), clock, store.scope(Dispatchers.Default))
        val drawn = runBlocking { withTimeout(TIMEOUT) { live.list.filterNotNull().first { it.rows.size == 1 } } }.rows.single()
        store.fillDisk()
        // Asked on the thread that tells of it, as it is told.
        val undoAsTold = CompletableDeferred<AgendaModel.Undo?>()
        store.scope().launch { live.editor.failed.collect { if (TASK in it) undoAsTold.complete(live.lastCheck.value) } }

        live.check(drawn)

        assertNull(runBlocking { withTimeout(TIMEOUT) { undoAsTold.await() } })
    }

    /** #205 decision 4: a check the store fails, as on a full disk, is no crash; the row stays as it was and the list says so. */
    @Test
    fun `a check the store fails leaves the row as it was, takes 되돌리기 away and says so, and the next check stored ends the line`() {
        pull(task(TASK, "보고서", "planned"))
        val drawn = row(TASK)
        store.fillDisk()

        model.check(drawn)

        assertEquals(emptyList<Throwable>(), uncaught.toList())
        assertEquals(setOf(TASK), model.editor.failed.value)
        assertNull(model.lastCheck.value)
        assertEquals(emptyList<Patch>(), sentPatches())
        assertFalse(row(TASK).checked)

        store.freeDisk()
        model.check(drawn)
        assertEquals(emptySet<String>(), model.editor.failed.value)
        assertEquals(mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive("planned")), JsonPrimitive("completed"))), sentPatch().set)
    }

    /** #15 decision 15, both ways: the form opened closes the Item, and an Item opened ends the form. */
    @Test
    fun `the create form open means no Item open, and close closes whichever is`() {
        pull(task(TASK, "보고서", "planned"))
        model.open(TASK)
        model.editor.typeReminder(TASK, "2026-03-05", "08:00")

        model.creator.start()

        assertNull(model.openItem.value)
        assertEquals("what was typed on it stays", TASK, model.editor.reminder.value?.itemId)
        model.creator.type { it.copy(title = "새 일") }
        model.creator.start()
        assertEquals("새 일", model.creator.form.value?.draft?.title)

        model.close()
        assertNull(model.creator.form.value)

        model.creator.start()
        model.open(TASK)
        assertNull(model.creator.form.value)
        model.close()
        assertNull(model.openItem.value)
    }

    /** #15 decision 15, its supplement: a row pressed by mistake ends the form, and the next "새 항목" has it as it was. */
    @Test
    fun `a form an Item opened over comes back whole, the Item closed or not`() {
        pull(task(TASK, "보고서", "planned"), task(OTHER, "읽기", "planned"))
        model.creator.start()
        model.creator.type { it.copy(title = "새 일", date = "2026-03-05", time = "11:00") }
        model.creator.typeReminder("2026-03-05", "08:00")
        model.creator.addReminder()
        model.creator.typeReminder("2026-03-0", "09")
        val typed = model.creator.form.value

        for (back in listOf({ model.open(OTHER) }, { model.close() })) {
            model.open(TASK)
            assertNull(model.creator.form.value)
            back()

            model.creator.start()

            assertEquals(typed, model.creator.form.value)
            assertNull(model.openItem.value)
        }
    }

    @Test
    fun `a form cancelled or stored does not come back`() {
        pull(task(TASK, "보고서", "planned"))
        val ends = mapOf<String, () -> Unit>(
            "cancelled" to { model.creator.cancel() },
            "stored" to { assertTrue(model.creator.save()) },
        )
        for ((how, end) in ends) {
            model.creator.start()
            model.creator.type { it.copy(title = "새 일") }
            end()
            assertNull(how, model.creator.form.value)

            model.creator.start()

            assertEquals(how, "", model.creator.form.value?.draft?.title)
            model.creator.cancel()
        }
    }

    /** Esc is back on a folding keyboard, and the back gesture is easily made while folding (D55). */
    @Test
    fun `back keeps what is typed on a form, and says that it waits until it is opened again`() {
        pull(task(TASK, "보고서", "planned"))
        val view = UserData(db).items().single { it.id == TASK }
        model.creator.start()
        model.close()
        assertEquals("nothing typed", emptyMap<String?, Any>(), model.creator.waiting.value)

        model.creator.start()
        model.creator.type { it.copy(title = "새 일") }
        model.close()
        model.open(TASK)
        model.creator.change(view)
        model.creator.type { it.copy(body = "길게 적은 본문") }
        model.close()
        assertNull(model.creator.form.value)
        assertEquals(TASK, model.openItem.value)
        assertEquals(setOf(null, TASK), model.creator.waiting.value.keys)

        model.creator.change(view)
        assertEquals("길게 적은 본문", model.creator.form.value?.draft?.body)
        assertEquals(setOf<String?>(null), model.creator.waiting.value.keys)
        model.creator.cancel()
        model.creator.start()
        assertEquals("새 일", model.creator.form.value?.draft?.title)
        assertEquals(emptySet<String?>(), model.creator.waiting.value.keys)
    }

    /** One looks something up on another destination in between (D55). */
    @Test
    fun `what is typed is there as the tab is back, and what nothing is typed on closes`() {
        pull(task(TASK, "보고서", "planned"))
        fun view() = UserData(db).items().single { it.id == TASK }

        model.creator.start()
        model.leave()
        assertNull(model.creator.form.value)

        model.creator.start()
        model.creator.type { it.copy(title = "새 일") }
        model.leave()
        assertEquals("새 일", model.creator.form.value?.draft?.title)

        model.open(TASK)
        model.leave()
        model.creator.change(view())
        model.leave()
        assertNull("nothing typed", model.creator.form.value)
        model.creator.change(view())
        model.creator.type { it.copy(body = "길게 적은 본문") }
        model.leave()
        assertEquals("길게 적은 본문", model.creator.form.value?.draft?.body)

        model.open(TASK)
        model.editor.startDue(view())
        model.leave()
        assertNull("nothing typed", model.editor.due.value)
        model.editor.startDue(view())
        model.editor.typeDue("2026-03-07", "19:00")
        model.editor.typeReminder(TASK, "2026-03-06", "")
        model.leave()
        assertEquals("2026-03-07" to "2026-03-06", model.editor.run { due.value?.date to reminder.value?.date })
        assertEquals(TASK, model.openItem.value)

        model.creator.start()
        assertEquals("the one set aside", "새 일", model.creator.form.value?.draft?.title)
    }

    /** Stored, it would be made a second time; failed, [ItemCreator.lost] tells of it. */
    @Test
    fun `a form being saved as an Item is opened over it does not come back, stored or failed`() {
        pull(task(TASK, "보고서", "planned"))
        val held = Held()
        val scope = CoroutineScope(SupervisorJob() + held)
        try {
            val live = AgendaModel(UserData(db), clock, scope)
            for (fails in listOf(false, true)) {
                live.creator.start()
                live.creator.type { it.copy(title = "새 일") }
                live.creator.save()
                if (fails) store.fillDisk()
                live.open(TASK)
                live.creator.start()
                assertEquals("", live.creator.form.value?.draft?.title)

                held.runAll()

                assertEquals("", live.creator.form.value?.draft?.title)
                assertEquals(if (fails) ItemCreator.Lost("새 일", 1) else null, live.creator.lost.value)
                live.creator.cancel()
            }
            assertEquals(1, UserData(db).items().count { it.title == "새 일" })
        } finally {
            scope.cancel()
        }
    }

    /** One the store failed is not being saved: what was typed is there to press again. */
    @Test
    fun `a form whose save failed comes back after an Item is opened over it`() {
        pull(task(TASK, "보고서", "planned"))
        store.fillDisk()
        model.creator.start()
        model.creator.type { it.copy(title = "새 일") }
        model.creator.save()
        assertEquals(true, model.creator.form.value?.failed)

        model.open(TASK)
        model.creator.start()

        assertEquals("새 일", model.creator.form.value?.draft?.title)
    }

    /** Two presses before the screen shows the first. */
    @Test
    fun `closing an Item twice keeps the form it was opened over`() {
        pull(task(TASK, "보고서", "planned"))
        model.creator.start()
        model.creator.type { it.copy(title = "새 일") }
        model.open(TASK)

        model.close()
        model.close()
        model.creator.start()

        assertEquals("새 일", model.creator.form.value?.draft?.title)
    }

    @Test
    fun `a form with a reminder alone typed comes back after an Item is opened over it`() {
        pull(task(TASK, "보고서", "planned"))
        model.creator.start()
        model.creator.typeReminder("2026-03-05", "")

        model.open(TASK)
        model.creator.start()

        assertEquals("2026-03-05", model.creator.form.value?.reminder?.date)
    }

    @Test
    fun `a check stored on the Item whose edit failed ends what was told of that edit`() {
        pull(task(TASK, "보고서", "planned"))
        store.fillDisk()
        model.editor.setProgress(UserData(db).items().single { it.id == TASK }, Progress.BLOCKED)
        assertEquals(setOf(TASK), model.editor.failed.value)

        store.freeDisk()
        model.check(row(TASK))
        rowWhen(TASK) { it.checked }

        assertEquals(emptySet<String>(), model.editor.failed.value)
    }

    @Test
    fun `an edit the store failed after another Item was opened is told of its Item until that Item's next save`() {
        pull(task(TASK, "보고서", "planned"), task(OTHER, "발표", "planned"))
        val held = Held()
        val scope = CoroutineScope(SupervisorJob() + held)
        fun view(id: String) = UserData(db).items().single { it.id == id }
        try {
            val live = AgendaModel(UserData(db), clock, scope)
            live.open(TASK)
            live.editor.setProgress(view(TASK), Progress.BLOCKED)
            store.fillDisk()
            live.open(OTHER)
            held.runAll()
            assertEquals(setOf(TASK), live.editor.failed.value)

            store.freeDisk()
            live.editor.setProgress(view(OTHER), Progress.BLOCKED)
            held.runAll()
            live.leave()
            live.open(TASK)
            assertEquals(setOf(TASK), live.editor.failed.value)

            live.editor.setProgress(view(TASK), Progress.BLOCKED)
            held.runAll()
            assertEquals(emptySet<String>(), live.editor.failed.value)
        } finally {
            scope.cancel()
        }
    }

    /** Taken back, it would go out over the completed the check wrote, and the Hub answers this device's own edit with a conflict. */
    @Test
    fun `a progress chosen on the Item after its check leaves nothing to take back, and one on another Item leaves it`() {
        pull(task(TASK, "보고서", "planned"), task(OTHER, "발표", "planned"))
        fun view(id: String) = UserData(db).items().single { it.id == id }
        model.check(row(TASK))
        rowWhen(TASK) { it.checked }

        model.open(OTHER)
        model.editor.setProgress(view(OTHER), Progress.BLOCKED)
        assertEquals(TASK, model.lastCheck.value?.itemId)

        model.open(TASK)
        model.editor.setProgress(view(TASK), Progress.BLOCKED)
        assertNull(model.lastCheck.value)
    }

    /**
     * #205 decision 1: a create form's save the store fails after the form closed is told on the tab, and neither the
     * tab left nor an Item opened, both ways a form closes, takes that away; only 닫기 does. The store is held, as a
     * busy IO thread holds it, so the form closes first.
     */
    @Test
    fun `a save lost after its form closed stays through the tab left and an Item opened, and ends with 닫기`() {
        store.fillDisk()
        val held = Held()
        val scope = CoroutineScope(SupervisorJob() + held)
        try {
            val live = AgendaModel(UserData(db), clock, scope)
            live.creator.start()
            live.creator.type { it.copy(title = "보고서") }
            live.creator.save()
            live.creator.cancel()
            held.runAll()
            assertEquals(ItemCreator.Lost("보고서", 1), live.creator.lost.value)

            live.open(TASK)
            live.close()
            live.leave()

            assertEquals(ItemCreator.Lost("보고서", 1), live.creator.lost.value)
            live.creator.dismissLost()
            assertNull(live.creator.lost.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a 되돌리기 pressed after its while on the clock sends nothing, though the timer has not run`() {
        pull(task(TASK, "보고서", "planned"))
        var now = Instant.parse("2026-03-04T01:00:00Z")
        val live = AgendaModel(UserData(db), TestClock { now }, store.scope())
        live.check(runBlocking { withTimeout(TIMEOUT) { live.list.filterNotNull().first { it.rows.size == 1 } } }.rows.single())
        assertEquals(1, sentPatches().size)

        now = now.plus(AgendaModel.UNDO_FOR)
        live.undo()

        assertEquals(1, sentPatches().size)
        assertNull(live.lastCheck.value)
    }

    /** #117 PR3: the line is decided per key, by this device's latest answer for that key. */
    @Test
    fun `a progress edit applied after a progress conflict takes the conflict line away`() {
        pull(task(TASK, "보고서", "planned"))
        checkLost()

        model.check(rowWhen(TASK) { it.conflicted })

        // One write, and two queries that read it one after the other: the list may show either first, and then both.
        rowWhen(TASK) { it.checked && !it.conflicted }
        assertEquals(emptySet<String>(), runBlocking { withTimeout(TIMEOUT) { model.conflicted.first { TASK !in it } } })
        assertEquals(emptyMap<String, Set<String>>(), lost())
    }

    /** Before PR3 an applied edit of the title took the line away, though progress still showed the other device's value. */
    @Test
    fun `an edit of another key leaves a progress conflict's line`() {
        pull(task(TASK, "보고서", "planned"))
        checkLost()

        patch(TASK, "title", JsonPrimitive("보고서 2"), JsonPrimitive("보고서"))
        patch(TASK, REMINDERS, NINE, JsonNull)

        assertEquals(mapOf(TASK to setOf(PROGRESS)), lost())
        assertTrue(rowWhen(TASK) { it.conflicted }.conflicted)
        assertEquals(setOf(TASK), runBlocking { withTimeout(TIMEOUT) { model.conflicted.first { TASK in it } } })
    }

    @Test
    fun `a reminders conflict goes with the next reminders applied, and a due time's with the next due time's`() {
        pull(task(TASK, "보고서", "planned"))
        patch(TASK, REMINDERS, NINE, Json.parseToJsonElement("""["2026-03-04T23:00:00.000Z"]"""))
        patch(TASK, DUE, JsonPrimitive("2026-03-06T01:00:00.000Z"), JsonPrimitive("2026-03-04T01:00:00.000Z"))
        assertEquals(mapOf(TASK to setOf(REMINDERS, DUE)), lost())

        // A progress edit applied answers neither key.
        model.check(row(TASK))
        assertEquals(mapOf(TASK to setOf(REMINDERS, DUE)), lost())

        patch(TASK, REMINDERS, NINE, JsonNull)
        assertEquals(mapOf(TASK to setOf(DUE)), lost())
        assertTrue(rowWhen(TASK) { it.conflicted }.conflicted)

        patch(TASK, DUE, JsonPrimitive("2026-03-07T01:00:00.000Z"), JsonPrimitive("2026-03-05T01:00:00.000Z"))
        assertEquals(emptyMap<String, Set<String>>(), lost())
        assertFalse(rowWhen(TASK) { !it.conflicted }.conflicted)
    }

    /** All that "고치기" writes may be lost (D55). */
    @Test
    fun `the title, the body, the start, the end and the course a change lost show the line too`() {
        val (moment, course) = listOf("2026-03-06T01:00:00.000Z", "00000000-0000-4000-8000-000000000001").map(::JsonPrimitive)
        pull(
            """{"id":"$TASK","kind":"exam","schema_version":1,"title":"중간고사","body":"1장","starts_at":"2026-03-05T01:00:00.000Z",
                "ends_at":"2026-03-05T02:00:00.000Z","fields":{"course_id":"00000000-0000-4000-8000-000000000002"},"rev":1}""",
        )
        val lost = HashSet<String>()
        for ((key, to) in listOf("title" to course, "body" to course, "starts_at" to moment, "ends_at" to moment, "fields.course_id" to course)) {
            patch(TASK, key, to, seen = JsonNull)
            lost += key
            assertEquals(mapOf(TASK to lost), lost())
        }
    }

    /** A due time saved with the reminders it moved, the owner writing the due time and keeping another device's reminders. */
    @Test
    fun `a partly applied edit shows the line for the key it lost only`() {
        pull(task(TASK, "보고서", "planned"))
        val drawn = UserData.Drawn(mapOf(DUE to JsonPrimitive("2026-03-05T01:00:00.000Z"), REMINDERS to Json.parseToJsonElement("""["2026-03-04T23:00:00.000Z"]""")))
        UserData(db).patch(EntityRef(MutableEntity.ITEM, TASK), drawn) { mapOf(DUE to JsonPrimitive("2026-03-06T01:00:00.000Z"), REMINDERS to NINE) }

        assertEquals(mapOf(TASK to setOf(REMINDERS)), lost())

        patch(TASK, DUE, JsonPrimitive("2026-03-07T01:00:00.000Z"), JsonPrimitive("2026-03-06T01:00:00.000Z"))
        assertEquals(mapOf(TASK to setOf(REMINDERS)), lost())
    }

    @Test
    fun `a conflict after an applied edit shows the line`() {
        pull(task(TASK, "보고서", "planned"))
        patch(TASK, "title", JsonPrimitive("보고서 2"), JsonPrimitive("보고서"))
        checkLost()

        assertTrue(rowWhen(TASK) { it.conflicted }.conflicted)
    }

    /** Checks TASK as it was drawn, while another device had it blocked meanwhile. */
    /**
     * A process that has read its Items and is at the form of TASK that the one before it left open: what is at [Place] is
     * to be put back, and [meanwhile] happens before that form is read.
     */
    private fun putBackLate(meanwhile: (AgendaModel) -> Unit): AgendaModel {
        pull(task(TASK, "보고서", "planned"), task(OTHER, "발표", "planned"))
        row(OTHER)
        val view = model.items.value!!.single { it.id == TASK }
        model.creator.change(view)
        model.creator.type { it.copy(title = "보고서 급함") }
        val later = AgendaModel(UserData(db), clock, store.scope(Dispatchers.Default))
        val read = CountDownLatch(1)
        later.creator.restore(model.creator.saved()!!) {
            read.await(TIMEOUT, TimeUnit.MILLISECONDS)
            view
        }
        eventually(later.items) { it?.size == 2 }

        later.putBack(place)
        meanwhile(later)
        read.countDown()
        runBlocking { withTimeout(TIMEOUT) { later.creator.restored() } }
        return later
    }

    private val place = AgendaModel.Place(TASK, hasForm = true)

    private fun <T> eventually(of: Flow<T>, holds: (T) -> Boolean): T = runBlocking { withTimeout(TIMEOUT) { of.first(holds) } }

    @Test
    fun `what the tab had open is put back once its form is read, and is its place until then`() {
        val later = putBackLate {
            assertNull(it.openItem.value)
            assertEquals(place, it.place())
        }

        assertEquals("보고서 급함", eventually(later.creator.form) { it != null }?.draft?.title)
        assertEquals(TASK, later.openItem.value)
        assertEquals(place, later.place())
    }

    @Test
    fun `what is opened before the tab is put back stays open`() {
        val later = putBackLate { it.open(OTHER) }

        // Nothing tells that what was to be put back is not.
        Thread.sleep(200)

        assertEquals(OTHER, later.openItem.value)
        assertNull(later.creator.form.value)
        assertEquals(setOf<String?>(TASK), later.creator.waiting.value.keys)
    }

    private fun checkLost() {
        val drawn = row(TASK)
        pull(task(TASK, "보고서", "blocked"))
        rowWhen(TASK) { it.progress == Progress.BLOCKED }
        model.check(drawn)
    }

    /** Applies a patch of [key] of the Item [id] over [seen], as an edit on another screen of this device does. */
    private fun patch(id: String, key: String, to: JsonElement, seen: JsonElement) {
        UserData(db).patch(EntityRef(MutableEntity.ITEM, id), UserData.Drawn(mapOf(key to seen))) { mapOf(key to to) }
    }

    /** The keys this device lost per Item, as the Outbox holds them now. */
    private fun lost(): Map<String, Set<String>> = runBlocking { withTimeout(TIMEOUT) { UserData(db).observeConflicted().first() } }

    private fun bucketOf(list: AgendaList, id: String): AgendaList.Bucket = list.buckets.entries.single { (_, rows) -> rows.any { it.itemId == id } }.key

    private fun row(id: String): AgendaList.Row = rowWhen(id) { true }

    private fun rowWhen(id: String, condition: (AgendaList.Row) -> Boolean): AgendaList.Row =
        listWhen { list -> list.rows.any { it.itemId == id && condition(it) } }.rows.first { it.itemId == id && condition(it) }

    private fun listWhen(condition: (AgendaList) -> Boolean): AgendaList =
        runBlocking { withTimeout(TIMEOUT) { model.list.filterNotNull().first(condition) } }

    private fun sentPatches(): List<Patch> = db.applied().map { it as Patch }

    private fun sentPatch(): Patch = sentPatches().single()

    private fun task(id: String, title: String, progress: String, due: String = "\"2026-03-05T01:00:00.000Z\"") =
        item(id, title, "task", """{"progress":"$progress"}""", due)

    private fun item(id: String, title: String, kind: String, fields: String, due: String): String =
        """{"id":"$id","kind":"$kind","schema_version":1,"title":"$title","due_at":$due,"fields":$fields,"rev":1}"""

    /** Has the owner hold [rows], written by another device. */
    private fun pull(vararg rows: String) = rows.forEach { db.hold(it) }

    private companion object {
        const val PROGRESS = "fields.progress"
        const val REMINDERS = "fields.reminders"
        const val DUE = "due_at"
        val NINE = Json.parseToJsonElement("""["2026-03-05T00:00:00.000Z"]""")
        const val TASK = "00000000-0000-4000-8000-0000000000a1"
        const val DONE = "00000000-0000-4000-8000-0000000000a2"
        const val OTHER = "00000000-0000-4000-8000-0000000000a3"
        const val ASSIGNMENT = "00000000-0000-4000-8000-0000000000b1"
        const val EXAM = "00000000-0000-4000-8000-0000000000c1"
        const val COURSE = "0b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"
        const val TIMEOUT = 10_000L
    }
}
