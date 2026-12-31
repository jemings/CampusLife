package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.agenda.AgendaList
import campuslife.android.agenda.ItemEdits.DUE
import campuslife.android.agenda.ItemEdits.PROGRESS
import campuslife.android.agenda.ItemEdits.REMINDERS
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.EntityRef
import campuslife.android.data.UserData
import campuslife.android.data.applied
import campuslife.android.data.hold
import campuslife.android.data.lose
import campuslife.wire.MutableEntity
import campuslife.wire.Patch
import campuslife.wire.Progress
import campuslife.wire.Seen
import campuslife.wire.SetEntry
import campuslife.wire.wireJson
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What each way a write can end on the owner makes of it (#239 decision 5): whether its value stands for the next write to go
 * over, and whether 되돌리기 may use it. The tests the iPad's WriteEndsTests has too have one name. What the model does waits
 * in [held] until [idle], as while another write has the store; what a screen drew is read here at once.
 */
@RunWith(AndroidJUnit4::class)
class WriteEndsTest {
    private enum class End(
        /** Its value is there. */
        val stands: Boolean,
    ) {
        TAKEN(true),

        /** As on a full disk. */
        NOT_STORED(false),
        CONFLICTED(false),

        /** One patch of two keys: the owner took this one and kept another device's value of the other. */
        TAKEN_IN_PART(true),

        /** The other way round. */
        CONFLICTED_IN_PART(false),
        ;

        val ofTwoKeys: Boolean get() = this == TAKEN_IN_PART || this == CONFLICTED_IN_PART
    }

    /** Wednesday 2026-03-04 10:00 in Seoul. */
    private val clock = Clock.fixed(Instant.parse("2026-03-04T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var held: Held
    private lateinit var store: ModelStore
    private lateinit var model: AgendaModel
    private val db: CampusLifeDatabase get() = store.db

    @Before
    fun open() {
        store = ModelStore(
            Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
                .allowMainThreadQueries().build(),
        )
        held = Held()
        model = window()
    }

    @After
    fun close() {
        held.release()
        store.close()
    }

    /** A model of its own on this store, as after a process died. */
    private fun window() = AgendaModel(UserData(db), clock, store.scope(held))

    /** What [run] makes of each of [ends], each in a store of its own. */
    private fun <T> each(ends: List<End>, run: (End) -> T): Map<End, T> = ends.associateWith { end ->
        close()
        open()
        run(end)
    }

    // The table.

    /** A screen drawn before another write saves over that write if it stands, and over what it drew if not. */
    @Test
    fun theNextWriteGoesOverOneThatStands() {
        val over = each(End.entries) { end ->
            pull(task("planned"))
            val before = drawn()
            write(Progress.BLOCKED, before, end)

            model.editor.setProgress(before, Progress.IN_PROGRESS)
            idle()

            sent().last()
        }

        assertEquals(End.entries.associateWith { set(if (it.stands) "blocked" else "planned", "in_progress") }, over)
    }

    /** A choice made since the check ends 되돌리기, and it does not come again when that choice was not stored (decision 4). */
    @Test
    fun aCheckIsTheLastActUntilAnotherIsMade() {
        val ends = End.entries.filterNot { it.ofTwoKeys }
        val undone = each(ends) { end ->
            pull(task("planned"))
            model.check(row())
            idle()

            write(Progress.BLOCKED, drawn(), end)

            model.lastCheck.value
        }

        assertEquals(ends.associateWith { null }, undone)
    }

    /** A check writes one key, so it cannot end in part. One that met a conflict stays without 되돌리기. */
    @Test
    fun aCheckIsTakenBackWhileItStands() {
        val ends = End.entries.filterNot { it.ofTwoKeys }
        val takenBack = each(ends) { end ->
            pull(task("planned"))
            val row = row()
            meets(end) { model.check(row) }
            eventually { (model.lastCheck.value != null) == end.stands }

            model.undo()
            idle()

            set("completed", "planned") in sent()
        }

        assertEquals(ends.associateWith { it.stands }, takenBack)
    }

    /** What was chosen before the check comes back if it stands, and else what that went over. */
    @Test
    fun anUndoPutsBackWhatStandsUnderTheCheck() {
        val ends = listOf(End.TAKEN, End.NOT_STORED, End.TAKEN_IN_PART)
        val back = each(ends) { end ->
            pull(task("planned"))
            val (before, row) = drawn() to row()
            write(Progress.BLOCKED, before, end)
            model.check(row)
            idle()

            model.undo()
            idle()

            sent().last()
        }

        assertEquals(ends.associateWith { set("completed", if (it.stands) "blocked" else "planned") }, back)
    }

    // The shortest orders of the facts (#239).

    @Test
    fun `a choice made on a drawing of the first of two goes over the second`() {
        pull(task("planned"))
        val live = AgendaModel(UserData(db, wrote = ::next), clock, store.scope(held))
        val before = drawn()
        after(1) { live.editor.setProgress(drawn(), Progress.INBOX) }

        live.editor.setProgress(before, Progress.IN_PROGRESS)
        live.editor.setProgress(before, Progress.BLOCKED)
        idle()

        assertEquals(listOf(set("planned", "in_progress"), set("in_progress", "blocked"), set("blocked", "inbox")), sent())
    }

    @Test
    fun `a choice goes over what is there when the one pressed before it was not stored`() {
        pull(task("planned"))
        val before = drawn()
        store.fillDisk()
        model.editor.setProgress(before, Progress.IN_PROGRESS)
        model.editor.setProgress(before, Progress.BLOCKED)
        idle()
        store.freeDisk()
        model.editor.setProgress(before, Progress.INBOX)
        idle()

        assertEquals(listOf(set("planned", "inbox")), sent())
    }

    @Test
    fun `a check of a row that does not show the choice before it goes over that, and is taken back to it`() {
        pull(task("planned"))
        val row = row()
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        model.check(row)
        idle()
        assertEquals(listOf(set("planned", "blocked"), set("blocked", "completed")), sent())

        model.undo()
        idle()

        assertEquals(set("completed", "blocked"), sent().last())
    }

    @Test
    fun `a choice made before the check is drawn goes over the check`() {
        pull(task("planned"))
        val item = drawn()
        model.check(row())
        model.editor.setProgress(item, Progress.BLOCKED)
        idle()

        assertEquals(listOf(set("planned", "completed"), set("completed", "blocked")), sent())
    }

    /** A check pressed again before the row shows it is one check, and is taken back as one. */
    @Test
    fun `a check pressed twice on one drawing is stored once, and taken back`() {
        pull(task("planned"))
        val row = row()
        model.check(row)
        model.check(row)
        idle()
        assertEquals(listOf(set("planned", "completed")), sent())

        model.undo()
        idle()

        assertEquals(set("completed", "planned"), sent().last())
    }

    /** Whichever thread is first, the choice pressed last is stored last (decision 2). */
    @Test
    fun `two writes are stored in the order they were pressed, whichever thread runs first`() {
        pull(task("planned"))
        idle()
        val item = drawn()

        model.editor.setProgress(item, Progress.IN_PROGRESS)
        model.check(row())
        model.editor.setProgress(item, Progress.BLOCKED)
        while (held.runLast()) Unit

        assertEquals(listOf(set("planned", "in_progress"), set("in_progress", "completed"), set("completed", "blocked")), sent())
    }

    // Another device's value is never followed (D18), and a value is this device's by who wrote it, not by what it says.

    @Test
    fun `a choice over this device's own write that another device's value followed is a conflict still`() {
        pull(task("planned"))
        val before = drawn()
        model.editor.setProgress(before, Progress.BLOCKED)
        idle()
        pull(task("inbox"))

        model.editor.setProgress(before, Progress.IN_PROGRESS)
        idle()

        assertEquals(set("blocked", "in_progress"), sent().last())
        assertEquals("inbox", progress())
    }

    @Test
    fun `an edit after another device put the old value back goes over that`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        pull(task("planned"))

        model.editor.setProgress(drawn(), Progress.IN_PROGRESS)
        idle()

        assertEquals(set("planned", "in_progress"), sent().last())
    }

    /** Nor after a conflict that was settled by writing the same value again over the other device's. */
    @Test
    fun aDraftDoesNotPassAnotherDevicesValueThatWasWrittenOverAfterAConflict() {
        val second = window()
        pull(report(5))
        startDue(8)
        val before = drawn()
        pull(report(9))
        save(6, second, before)
        for (day in listOf(6, 7)) save(day, second)
        assertEquals(listOf(due(5, 6), due(9, 6), due(6, 7)), sent())

        model.editor.saveDue(drawn())
        idle()

        assertEquals(due(5, 8), sent().last())
        assertEquals(JsonPrimitive(at(7)), drawn().row[DUE])
    }

    /** Whoever wrote the 6th the draft drew, this device wrote it again after another device's 9th, which the draft did not see. */
    @Test
    fun aDraftDoesNotPassTheSameValueWrittenAgain() {
        for (isOurs in listOf(true, false)) {
            close()
            open()
            val second = window()
            pull(report(5))
            for ((day, ours) in listOf(6 to isOurs, 9 to false, 6 to true, 7 to true)) {
                if (ours) save(day, second) else pull(report(day))
                if (model.editor.due.value == null) startDue(8)
            }

            model.editor.saveDue(drawn())
            idle()

            assertEquals("$isOurs", due(6, 8), sent().last())
        }
    }

    // What the user chose is never lost without a word.

    /**
     * 끝냄 pressed, and 계획 chosen over it while another device's value takes its place: 계획 is what the check went over, but
     * not what is there. It goes over the 끝냄 the user saw, for the owner to keep it in a conflict.
     */
    @Test
    fun aChoiceGoesOutThoughOnlyAnotherDevicesValueMakesItOne() {
        pull(task("planned"))
        model.check(row())
        idle()
        model.editor.setProgress(drawn(), Progress.PLANNED)
        pull(task("blocked"))
        idle()

        assertEquals(set("completed", "planned"), sent().last())
        assertEquals("blocked", progress())
    }

    /** 막힘, and 계획 again, chosen on one drawing of 계획 while another device's 취소 is there: 막힘 lost to it, and so does 계획. */
    @Test
    fun `a choice of the value drawn is written though the one pressed before it lost to another device's`() {
        pull(task("planned"))
        val item = drawn()
        pull(task("cancelled"))
        model.editor.setProgress(item, Progress.BLOCKED)
        model.editor.setProgress(item, Progress.PLANNED)
        idle()

        assertEquals(listOf(set("planned", "blocked"), set("planned", "planned")), sent())
    }

    @Test
    fun `a choice made again is written though the one between lost to another device's value`() {
        pull(task("planned"))
        val item = drawn()
        model.editor.setProgress(item, Progress.COMPLETED)
        idle()
        pull(task("cancelled"))
        model.editor.setProgress(item, Progress.BLOCKED)
        model.editor.setProgress(item, Progress.COMPLETED)
        idle()

        assertEquals(listOf(set("completed", "blocked"), set("planned", "completed")), sent().takeLast(2))
    }

    /** 막힘 and 계획 of one drawing were both taken, and another device's 취소 is there since: 계획 chosen again is said again. */
    @Test
    fun `a choice of the value drawn is written again over another device's value since`() {
        pull(task("planned"))
        val item = drawn()
        model.editor.setProgress(item, Progress.BLOCKED)
        model.editor.setProgress(item, Progress.PLANNED)
        idle()
        pull(task("cancelled"))

        model.editor.setProgress(item, Progress.PLANNED)
        idle()

        assertEquals(set("planned", "planned"), sent().last())
    }

    /** Nothing of this device since the drawing of its own 막힘: that value is no choice, though another device's is here. */
    @Test
    fun `the value drawn is no choice though another device's is here, unless this device wrote since`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        val item = drawn()
        pull(task("cancelled"))

        model.editor.setProgress(item, Progress.BLOCKED)
        idle()

        assertEquals(1, sent().size)
    }

    /** A check that says again what is there already is still the one to take back. */
    @Test
    fun `a check that finds its value stored is taken back`() {
        pull(task("planned"))
        val row = row()
        model.editor.setProgress(drawn(), Progress.COMPLETED)
        model.check(row)
        idle()

        model.undo()
        idle()

        assertEquals(listOf(set("planned", "completed"), set("completed", "planned")), sent())
    }

    /** With only its own failed write in the way there is nothing to say: what was chosen is there. */
    @Test
    fun aChoiceThatIsThereAlreadyIsNotWritten() {
        pull(task("planned"))
        val item = drawn()
        store.fillDisk()
        model.editor.setProgress(item, Progress.COMPLETED)
        idle()
        store.freeDisk()

        model.editor.setProgress(item, Progress.PLANNED)
        idle()

        assertEquals(emptyList<Any>(), sent())
        assertEquals("planned", progress())
    }

    /** An 되돌리기 chose nothing of its own: with its check gone there is nothing to put back, whatever shows there now. */
    @Test
    fun anUndoWhoseCheckGaveWayToAnotherDevicesValueWritesNothing() {
        pull(task("planned"))
        val row = row()
        pull(task("in_progress"))
        model.check(row)
        model.undo()
        idle()

        assertEquals(listOf(set("planned", "completed")), sent())
        assertEquals("in_progress", progress())
    }

    /** Nor does it take back a check before its own, though that is the last one stored. */
    @Test
    fun anUndoWhoseCheckWasNotStoredLeavesTheOneBeforeIt() {
        pull(task("planned"))
        model.check(row())
        idle()
        val row = row()
        store.fillDisk()
        model.uncheck(row)
        idle()
        model.check(row)
        model.undo()
        idle()
        store.freeDisk()

        assertEquals(1, sent().size)
        assertEquals("completed", progress())
    }

    /**
     * This device's 막힘 lost to another device's value, and was then chosen there: the check goes over that one, and is taken
     * back to it, not to what the lost one went over.
     */
    @Test
    fun `되돌리기 puts back a value that equals one this device lost before`() {
        pull(task("planned"))
        val item = drawn()
        pull(task("cancelled"))
        model.editor.setProgress(item, Progress.BLOCKED)
        idle()
        pull(task("blocked"))
        model.check(row())
        idle()

        model.undo()
        idle()

        assertEquals(listOf(set("blocked", "completed"), set("completed", "blocked")), sent().takeLast(2))
    }

    /** The due time moved to the 6th, and back to the 5th over that, while another device's 9th is here. */
    @Test
    fun aDueTimePutBackGoesOutOverAnotherDevicesValue() {
        pull(report(5))
        save(6, model)
        startDue(5)
        pull(report(9))
        model.editor.saveDue(drawn())
        idle()

        assertEquals(due(6, 5), sent().last())
        assertNull(model.editor.due.value)
    }

    /** The due time put back is the one here, to its seconds, and nothing is written. */
    @Test
    fun aDueTimePutBackToTheOneHereIsNotSent() {
        pull(report("2026-03-05T01:00:30.000Z"))
        store.fillDisk()
        save(6, model)
        store.freeDisk()
        startDue(5)
        model.editor.saveDue(drawn())
        idle()

        assertEquals(emptyList<Any>(), sent())
        assertNull(model.editor.due.value)
        assertEquals(JsonPrimitive("2026-03-05T01:00:30.000Z"), drawn().row[DUE])
    }

    /** Typing starts from the drawing, and what the fields show is saved over what stands: here the value drawn, to its seconds. */
    @Test
    fun `a due time put back before its save is drawn is stored, to its seconds`() {
        pull(report("2026-03-05T01:00:30.000Z"))
        val item = drawn()
        model.editor.startDue(item)
        model.editor.typeDue("2026-03-06", "10:00")
        model.editor.saveDue(item)
        idle()

        model.editor.startDue(item)
        model.editor.saveDue(item)
        idle()

        val back = SetEntry(Seen.Value(JsonPrimitive(at(6))), JsonPrimitive("2026-03-05T01:00:30.000Z"))
        assertEquals(mapOf(DUE to back), sent().last())
        assertNull(model.editor.due.value)
    }

    /** What an edit makes of the reminders it makes of those that stand as it is stored, not of those drawn as it was pressed. */
    @Test
    fun `reminders edited in a row on one drawing keep every edit, a due time moved among them`() {
        pull(report(5, reminders = "[\"2026-03-04T12:00:00.000Z\"]"))
        val item = drawn()
        startDue(6)
        val second = window()
        for (time in listOf("08:00", "09:00")) {
            second.editor.typeReminder(TASK, "2026-03-04", time)
            second.editor.addReminder(item)
        }
        second.editor.removeReminder(item, Instant.parse("2026-03-04T12:00:00Z"))
        idle()
        model.editor.saveDue(item)
        idle()

        val last = sent().last()
        assertEquals(due(5, 6).getValue(DUE), last[DUE])
        assertEquals(json("[\"2026-03-04T23:00:00.000Z\",\"2026-03-05T00:00:00.000Z\"]"), last.getValue(REMINDERS).to)
        assertEquals(json("[\"2026-03-03T23:00:00.000Z\",\"2026-03-04T00:00:00.000Z\"]"), drawnBefore(last))
    }

    // What cannot be read, and what is lost.

    /** What a write goes over hangs on the owner's answers: with one that does not read, nothing is written and the user is told. */
    @Test
    fun aWriteWaitsForTheHubsAnswersToBeRead() {
        pull(task("planned"))
        val item = drawn()
        pull(task("inbox"))
        model.editor.setProgress(item, Progress.BLOCKED)
        idle()
        db.openHelper.writableDatabase.execSQL("UPDATE mutation_outbox SET result = '{'")

        model.editor.setProgress(item, Progress.IN_PROGRESS)
        idle()

        assertEquals(1, sent().size)
        assertEquals(setOf(TASK), model.editor.failed.value)
    }

    @Test
    fun `an edit of an Item that is not here is told as not stored, and keeps the due time typed`() {
        pull(report(5))
        startDue(6)
        model.editor.saveDue(drawn())
        db.lose()
        idle()

        assertEquals(setOf(TASK), model.editor.failed.value)
        assertEquals("2026-03-06" to false, model.editor.due.value?.let { it.date to it.saving })
        pull(report(5))
        model.editor.saveDue(drawn())
        idle()
        assertEquals(listOf(due(5, 6)), sent())
        assertEquals(emptySet<String>(), model.editor.failed.value)
        assertNull(model.editor.due.value)
    }

    @Test
    fun `a check of an Item that is not here is told as not stored`() {
        pull(task("planned"))
        model.check(row())
        db.lose()
        idle()

        assertEquals(setOf(TASK), model.editor.failed.value)
        assertEquals(emptyList<Any>(), sent())
    }

    /** Gone to the trash on another device, it leaves the screen, which tells it: nothing failed. */
    @Test
    fun `an edit of an Item gone to the trash is not told as failed, and leaves no due time locked`() {
        pull(report(5))
        startDue(6)
        model.editor.saveDue(drawn())
        pull(JsonObject(report(5) + ("deleted_at" to JsonPrimitive("2026-03-04T00:00:00.000Z"))))
        idle()

        assertEquals(emptySet<String>(), model.editor.failed.value)
        assertEquals(false, model.editor.due.value?.saving)
        assertEquals(emptyList<Any>(), sent())
    }

    /**
     * A press that waits for the store is in memory only: with the process it is lost. The app that starts again shows the value
     * stored, says nothing of the press, and its next edit goes over what it draws.
     */
    @Test
    fun `a press that waits as the process dies is lost, and the next edit goes over what is stored`() {
        pull(task("planned"))
        val process = store.scope(held)
        val live = AgendaModel(UserData(db), clock, process)
        val item = drawn()
        live.editor.setProgress(item, Progress.IN_PROGRESS)
        idle()
        live.editor.setProgress(item, Progress.BLOCKED)
        process.cancel()
        idle()

        val restarted = window()
        assertEquals("in_progress", progress())
        restarted.editor.setProgress(drawn(), Progress.INBOX)
        idle()

        assertTrue(restarted.editor.failed.value.isEmpty())
        assertEquals(listOf(set("planned", "in_progress"), set("in_progress", "inbox")), sent())
    }

    // -

    private var writes = 0
    private var hook: Pair<Int, () -> Unit>? = null

    /** Runs [then] once the write of that [number] is stored, before the next one is. */
    private fun after(number: Int, then: () -> Unit) {
        writes = 0
        hook = number to then
    }

    private fun next() {
        writes += 1
        hook?.takeIf { it.first == writes }?.second?.invoke()
    }

    private fun idle() = held.runAll()

    private fun eventually(condition: () -> Boolean) {
        val end = System.nanoTime() + TIMEOUT_NS
        while (!condition()) {
            assertTrue("not in time", System.nanoTime() < end)
            idle()
            Thread.sleep(1)
        }
    }

    /** The progress [to] chosen on [item], and its write ended so. */
    private fun write(to: Progress, item: UserData.ItemView, end: End) = meets(end) {
        if (end.ofTwoKeys) patchTwo(item, to) else model.editor.setProgress(item, to)
    }

    /** What [write] writes meets what makes it end so. */
    private fun meets(end: End, write: () -> Unit) {
        when (end) {
            End.TAKEN -> Unit
            End.NOT_STORED -> store.fillDisk()
            End.CONFLICTED, End.CONFLICTED_IN_PART -> pull(task("cancelled"))
            End.TAKEN_IN_PART -> pull(task(progress()!!, reminders = "[\"2026-03-04T11:00:00.000Z\"]"))
        }
        write()
        idle()
        if (end == End.NOT_STORED) store.freeDisk()
    }

    private fun patchTwo(item: UserData.ItemView, to: Progress) {
        val changes = mapOf(PROGRESS to json("\"${wire(to)}\""), REMINDERS to json("[\"2026-03-04T12:00:00.000Z\"]"))
        val drawn = UserData.Drawn(mapOf(PROGRESS to json("\"planned\""), REMINDERS to JsonNull), item.mark)
        UserData(db).patch(EntityRef(MutableEntity.ITEM, item.id), drawn) { changes }
    }

    private fun drawn(): UserData.ItemView = UserData(db).item(TASK)!!

    private fun row(): AgendaList.Row = AgendaList.of(UserData(db).items(), emptySet(), LocalDate.of(2026, 3, 4)).rows.single()

    private fun progress(): String? = ((drawn().row["fields"] as JsonObject)["progress"] as? JsonPrimitive)?.content

    /** What the patches of this device set, in their order, whatever became of them. */
    private fun sent(): List<Map<String, SetEntry>> =
        db.applied().map { (it as Patch).set }

    private fun set(from: String, to: String): Map<String, SetEntry> =
        mapOf(PROGRESS to SetEntry(Seen.Value(JsonPrimitive(from)), JsonPrimitive(to)))

    private fun due(from: Int, to: Int): Map<String, SetEntry> = mapOf(DUE to SetEntry(Seen.Value(JsonPrimitive(at(from))), JsonPrimitive(at(to))))

    private fun drawnBefore(set: Map<String, SetEntry>): JsonElement = (set.getValue(REMINDERS).seen as Seen.Value).from

    /** 10:00 in Seoul on that [day] of March. */
    private fun at(day: Int) = "2026-03-0${day}T01:00:00.000Z"

    private fun startDue(day: Int) {
        model.editor.startDue(drawn())
        model.editor.typeDue("2026-03-0$day", "10:00")
    }

    /** The due time typed in [editor] and stored. */
    private fun save(day: Int, editor: AgendaModel, item: UserData.ItemView = drawn()) {
        editor.editor.startDue(item)
        editor.editor.typeDue("2026-03-0$day", "10:00")
        editor.editor.saveDue(item)
        idle()
    }

    private fun wire(progress: Progress): String = (wireJson.encodeToJsonElement(Progress.serializer(), progress) as JsonPrimitive).content

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun task(progress: String, reminders: String? = null) =
        item(at(5), """{"progress":"$progress"${reminders?.let { ""","reminders":$it""" }.orEmpty()}}""")

    private fun report(day: Int, reminders: String = "[]") = item(at(day), """{"progress":"planned","reminders":$reminders}""")

    private fun report(due: String) = item(due, """{"progress":"planned"}""")

    private fun item(due: String, fields: String) =
        json("""{"id":"$TASK","kind":"task","schema_version":1,"title":"보고서","due_at":"$due","fields":$fields,"rev":1}""") as JsonObject

    /** Another device's write of the Item. */
    private fun pull(item: JsonObject) {
        db.hold(item.toString())
    }

    private companion object {
        const val TASK = "00000000-0000-4000-8000-0000000000a1"
        /** Shorter than AgendaModel.UNDO_FOR, which ends 되돌리기 too. */
        const val TIMEOUT_NS = 5_000_000_000L
    }
}
