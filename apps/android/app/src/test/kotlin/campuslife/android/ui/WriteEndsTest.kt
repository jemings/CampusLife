package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.agenda.AgendaList
import campuslife.android.agenda.ItemEdits.DUE
import campuslife.android.agenda.ItemEdits.PROGRESS
import campuslife.android.agenda.ItemEdits.REMINDERS
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.EntityRef
import campuslife.android.data.HubCopies
import campuslife.android.data.SyncMeta
import campuslife.android.data.SyncStore
import campuslife.android.data.UserData
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.EntityName
import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.Progress
import campuslife.wire.RejectReason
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * What each way a write can end makes of it (#239 decision 5), as the iPad's WriteEndsTests asks it: whether its value stands
 * for the next write to go over, and whether 되돌리기 may use it. The tests the two have in common have one name. What the
 * model does waits in [held] until [idle], as while a sync pass has the store; what a screen drew is read here at once.
 */
@RunWith(AndroidJUnit4::class)
class WriteEndsTest {
    private enum class End(
        /** Its value is what the Hub has, or will as far as this device knows. */
        val stands: Boolean,
    ) {
        /** In the Outbox, not answered. */
        STORED(true),
        TAKEN(true),

        /** As on a full disk. */
        NOT_STORED(false),
        REFUSED(false),

        /** The Item is in the trash: refused, and kept in a conflict record. */
        RECORDED(false),

        /** The Hub took no batch with it, so the device keeps it as refused with no answer. */
        SET_ASIDE(false),
        CONFLICTED(false),

        /** One patch of two keys: the Hub took this one and kept another device's value of the other. */
        TAKEN_IN_PART(true),

        /** The other way round. */
        CONFLICTED_IN_PART(false),

        /** It met a conflict, and goes to the Hub again as if never answered, since that was restored (D24). */
        SENT_AGAIN(true),
        ;

        val ofTwoKeys: Boolean get() = this == TAKEN_IN_PART || this == CONFLICTED_IN_PART
    }

    @get:Rule
    val folder = TemporaryFolder()

    /** Wednesday 2026-03-04 10:00 in Seoul. */
    private val clock = Clock.fixed(Instant.parse("2026-03-04T01:00:00Z"), ZoneOffset.UTC)
    private lateinit var held: Held
    private lateinit var store: ModelStore
    private lateinit var sync: SyncStore
    private lateinit var model: AgendaModel
    private var rev = 0L
    private val db: CampusLifeDatabase get() = store.db

    @Before
    fun open() {
        store = ModelStore(
            Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
                .allowMainThreadQueries().build(),
        )
        sync = SyncStore(db, BlobFiles(folder.newFolder()), clock, HubCopies(folder.newFolder(), clock))
        db.syncMeta().put(SyncMeta(hubId = HUB, epoch = EPOCH, cursor = 0))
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
            answerAll()

            write(Progress.BLOCKED, drawn(), end)

            model.lastCheck.value
        }

        assertEquals(ends.associateWith { null }, undone)
    }

    /** A check writes one key, so it cannot end in part. One that met a conflict stays without 되돌리기, sent again or not. */
    @Test
    fun aCheckIsTakenBackWhileItStands() {
        val ends = End.entries.filterNot { it.ofTwoKeys }
        val takenBack = each(ends) { end ->
            pull(task("planned"))
            if (end == End.NOT_STORED) store.fillDisk()
            model.check(row())
            idle()
            if (end == End.NOT_STORED) store.freeDisk()
            val stands = end.stands && end != End.SENT_AGAIN
            answer(end) { if (!stands) eventually { model.lastCheck.value == null } }
            assertEquals("$end", stands, model.lastCheck.value != null)

            model.undo()
            idle()

            set("completed", "planned") in sent()
        }

        assertEquals(ends.associateWith { it.stands && it != End.SENT_AGAIN }, takenBack)
    }

    /** What was chosen before the check comes back if it stands, and else what that went over. */
    @Test
    fun anUndoPutsBackWhatStandsUnderTheCheck() {
        val back = each(End.entries) { end ->
            pull(task("planned"))
            val (before, row) = drawn() to row()
            write(Progress.BLOCKED, before, end) {
                model.check(row)
                idle()
            }

            model.undo()
            idle()

            sent().last()
        }

        assertEquals(End.entries.associateWith { set("completed", if (it.stands) "blocked" else "planned") }, back)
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
    fun `a choice pressed on the drawing of one the Hub then refused goes over what the Hub has`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.IN_PROGRESS)
        idle()
        val item = drawn()
        model.editor.setProgress(item, Progress.BLOCKED)
        refuseAll()
        idle()

        assertEquals(listOf(set("planned", "blocked")), sent())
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
        answerAll()
        pull(task("inbox"))

        model.editor.setProgress(before, Progress.IN_PROGRESS)
        idle()

        assertEquals(listOf(set("blocked", "in_progress")), sent())
    }

    @Test
    fun `an edit after another device put the old value back goes over that`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        answerAll()
        pull(task("blocked"))
        pull(task("planned"))

        model.editor.setProgress(drawn(), Progress.IN_PROGRESS)
        idle()

        assertEquals(listOf(set("planned", "in_progress")), sent())
    }

    /** This device's 6th was refused, another device wrote the 6th, and this one went over that. A draft begun at the 5th saw none of it. */
    @Test
    fun aDraftDoesNotPassAnotherDevicesValueThatEqualsARefusedOneOfThisDevice() {
        val second = window()
        pull(report(5))
        startDue(8)
        save(6, second)
        refuseAll()
        pull(report(6))
        save(7, second)
        answerAll()
        pull(report(7))

        model.editor.saveDue(drawn())
        idle()

        assertEquals(listOf(due(5, 8)), sent())
    }

    /** Nor after a conflict that was settled by writing the same value again over the other device's. */
    @Test
    fun aDraftDoesNotPassAnotherDevicesValueThatWasWrittenOverAfterAConflict() {
        val second = window()
        pull(report(5))
        startDue(8)
        save(6, second)
        conflictAll(DUE)
        pull(report(9))
        for (day in listOf(6, 7)) {
            save(day, second)
            answerAll()
            pull(report(day))
        }

        model.editor.saveDue(drawn())
        idle()

        assertEquals(listOf(due(5, 8)), sent())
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
                if (ours) {
                    save(day, second)
                    answerAll()
                }
                pull(report(day))
                if (model.editor.due.value == null) startDue(8)
            }

            model.editor.saveDue(drawn())
            idle()

            assertEquals("$isOurs", listOf(due(6, 8)), sent())
        }
    }

    /** The first of two was refused and the second waits still: a draft begun before both goes over the second. */
    @Test
    fun aDraftGoesOverAWriteThatStandsOnARefusedOne() {
        val second = window()
        pull(report(5))
        startDue(8)
        save(6, second)
        save(7, second)
        refuse(waiting().first())

        model.editor.saveDue(drawn())
        idle()

        assertEquals(due(7, 8), sent().last())
    }

    /**
     * The first of two was refused in one pass and the second in the next: the third goes over what the Hub has, not over the
     * value of the first, which this device knows was refused.
     */
    @Test
    fun aChoiceOverTwoRefusedInTwoPassesGoesOverTheValueTheHubHas() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.IN_PROGRESS)
        idle()
        model.editor.setProgress(drawn(), Progress.COMPLETED)
        idle()
        refuse(waiting().first())
        val item = drawn()
        model.editor.setProgress(item, Progress.BLOCKED)
        refuseAll()
        idle()

        assertEquals(listOf(set("planned", "blocked")), sent())
    }

    /**
     * A write that was refused stands again once the Hub was restored and it goes out again (D24): one pressed meanwhile on a
     * screen that showed the Item without it goes over it all the same.
     */
    @Test
    fun aChoiceThatWaitsAsARefusedOneGoesOutAgainGoesOverThat() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        record(waiting().first())
        val item = drawn()
        assertEquals("planned", progress())
        model.editor.setProgress(item, Progress.IN_PROGRESS)
        sync.epochChanged(EPOCH_2)
        pull(task("planned"))
        idle()

        assertEquals(listOf(set("planned", "blocked"), set("blocked", "in_progress")), sent())
    }

    /** Two pressed on one drawing of what this device wrote, which the Hub is sent again meanwhile. */
    @Test
    fun `two choices on a drawing of this device's own write go one over the other, though that goes out again`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        answerAll()
        pull(task("blocked"))
        val item = drawn()
        model.editor.setProgress(item, Progress.IN_PROGRESS)
        model.editor.setProgress(item, Progress.INBOX)
        sync.epochChanged(EPOCH_2)
        pull(task("planned"))
        idle()

        assertEquals(listOf(set("planned", "blocked"), set("blocked", "in_progress"), set("in_progress", "inbox")), sent())
    }

    /** An unsent write takes a new place behind those sent before as the epoch changes: it is the one the screen drew still. */
    @Test
    fun `a choice on the drawing of a write that is queued anew and then refused goes over what the Hub has`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        val item = drawn()
        model.editor.setProgress(item, Progress.IN_PROGRESS)
        sync.epochChanged(EPOCH_2)
        pull(task("planned"))
        refuseAll()
        idle()

        assertEquals(listOf(set("planned", "in_progress")), sent())
    }

    /** An 되돌리기 that waits goes over its check all the same, not over one refused before that and out again. */
    @Test
    fun anUndoGoesOverItsCheckThoughAnOlderWriteGoesOutAgain() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        record(waiting().first())
        model.check(row())
        idle()
        model.undo()
        sync.epochChanged(EPOCH_2)
        pull(task("planned"))
        idle()

        assertEquals(listOf(set("planned", "blocked"), set("planned", "completed"), set("completed", "planned")), sent())
    }

    /** One the Hub had taken and another device went over since: shown again it is this device's, and refused this time it leaves what it went over. */
    @Test
    fun aWriteThatGoesOutAgainOverAnotherDevicesValueIsThisDevicesAgain() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        answerAll()
        pull(task("blocked"))
        pull(task("completed"))
        sync.epochChanged(EPOCH_2)
        pull(task("planned"))
        val item = drawn()
        assertEquals("blocked", progress())
        refuseAll()

        model.editor.setProgress(item, Progress.IN_PROGRESS)
        idle()

        assertEquals(listOf(set("planned", "in_progress")), sent())
    }

    // What the user chose is never lost without a word.

    /**
     * 끝냄 pressed, and 계획 chosen over it while the pass brings another device's value in its place: 계획 is what the check went
     * over, but not what is there. It goes out over the 끝냄 the user saw, for the Hub to keep it in a conflict.
     */
    @Test
    fun aChoiceGoesOutThoughOnlyAnotherDevicesValueMakesItOne() {
        for (isConflict in listOf(true, false)) {
            close()
            open()
            pull(task("planned"))
            model.check(row())
            idle()
            val item = drawn()
            model.editor.setProgress(item, Progress.PLANNED)
            if (isConflict) conflictAll(PROGRESS) else refuseAll()
            pull(task("blocked"))
            idle()

            assertEquals("$isConflict", listOf(set("completed", "planned")), sent())
            assertEquals("$isConflict", "planned", progress())
        }
    }

    /** The answer tells of another device's value before the pull brings it. */
    @Test
    fun `a choice of the old value goes out though the value the Hub kept instead is not here yet`() {
        pull(task("planned"))
        model.check(row())
        idle()
        model.editor.setProgress(drawn(), Progress.PLANNED)
        conflictAll(PROGRESS)
        idle()

        assertEquals(listOf(set("completed", "planned")), sent())
    }

    /**
     * 막힘, and 계획 again, chosen on one drawing of 계획 while another device's 취소 is at the Hub. 막힘 has lost to it as 계획 is
     * stored: nothing of this device is over 계획, but the Hub has another value.
     */
    @Test
    fun `a choice of the value drawn goes out though the one pressed before it lost to another device's`() {
        pull(task("planned"))
        val item = drawn()
        model.editor.setProgress(item, Progress.BLOCKED)
        idle()
        model.editor.setProgress(item, Progress.PLANNED)
        conflictAll(PROGRESS)
        idle()

        assertEquals(listOf(set("planned", "planned")), sent())
    }

    @Test
    fun `a choice made again goes out though the one between lost to another device's value`() {
        pull(task("planned"))
        val item = drawn()
        model.editor.setProgress(item, Progress.COMPLETED)
        idle()
        answerAll()
        model.editor.setProgress(item, Progress.BLOCKED)
        idle()
        model.editor.setProgress(item, Progress.COMPLETED)
        conflictAll(PROGRESS)
        idle()

        assertEquals(listOf(set("planned", "completed")), sent())
    }

    /** One that waits already sets what is chosen: pressed again on the old drawing, nothing more goes out until that one has lost too. */
    @Test
    fun `a choice pressed again on one drawing while it waits goes out once`() {
        for (chosen in listOf(Progress.PLANNED, Progress.COMPLETED)) {
            close()
            open()
            pull(task("planned"))
            val item = drawn()
            if (chosen == Progress.COMPLETED) {
                model.editor.setProgress(item, chosen)
                idle()
                answerAll()
            }
            model.editor.setProgress(item, Progress.BLOCKED)
            idle()
            conflictAll(PROGRESS)

            repeat(3) { model.editor.setProgress(item, chosen) }
            idle()
            assertEquals(listOf(set("planned", wire(chosen))), sent())

            conflictAll(PROGRESS)
            model.editor.setProgress(item, chosen)
            idle()
            assertEquals("lost too", listOf(set("planned", wire(chosen))), sent())
        }
    }

    /** The Hub took 끝냄, and another device's 취소 since is read here: 끝냄 is chosen anew, and once. */
    @Test
    fun `a choice another device's value took the place of goes out once however often it is pressed`() {
        pull(task("planned"))
        val item = drawn()
        model.editor.setProgress(item, Progress.COMPLETED)
        idle()
        answerAll()
        pull(task("cancelled"))

        repeat(3) { model.editor.setProgress(item, Progress.COMPLETED) }
        idle()

        assertEquals(listOf(set("planned", "completed")), sent())
    }

    /** 막힘 and 계획 of one drawing were both taken, and another device's 취소 is read here since: 계획 chosen again is said again, once. */
    @Test
    fun `a choice of the value drawn goes out again over another device's value since`() {
        pull(task("planned"))
        val item = drawn()
        model.editor.setProgress(item, Progress.BLOCKED)
        idle()
        answerAll()
        model.editor.setProgress(item, Progress.PLANNED)
        idle()
        answerAll()
        pull(task("cancelled"))

        repeat(2) { model.editor.setProgress(item, Progress.PLANNED) }
        idle()

        assertEquals(listOf(set("planned", "planned")), sent())
    }

    /** Nothing of this device since the drawing of its own 막힘: that value is no choice, though another device's is here. */
    @Test
    fun `the value drawn is no choice though another device's is here, unless this device wrote since`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        answerAll()
        val item = drawn()
        pull(task("cancelled"))

        model.editor.setProgress(item, Progress.BLOCKED)
        idle()

        assertEquals(emptyList<Any>(), sent())
    }

    /** A check that says again what waits is still the one to take back. */
    @Test
    fun `a check that finds its value waiting is taken back`() {
        pull(task("planned"))
        val (item, row) = drawn() to row()
        model.editor.setProgress(item, Progress.COMPLETED)
        idle()
        answerAll()
        model.editor.setProgress(item, Progress.BLOCKED)
        idle()
        conflictAll(PROGRESS)
        model.editor.setProgress(item, Progress.COMPLETED)
        model.check(row)
        idle()

        model.undo()
        idle()

        assertEquals(listOf(set("planned", "completed"), set("completed", "planned")), sent())
    }

    /** That check is the waiting write, not the same value taken before: once the write has lost, there is nothing to take back. */
    @Test
    fun `a check that finds its value waiting ends as that one loses`() {
        pull(task("planned"))
        val (item, row) = drawn() to row()
        model.editor.setProgress(item, Progress.COMPLETED)
        idle()
        answerAll()
        model.editor.setProgress(item, Progress.BLOCKED)
        idle()
        conflictAll(PROGRESS)
        model.editor.setProgress(item, Progress.COMPLETED)
        model.check(row)
        idle()
        conflictAll(PROGRESS)

        model.undo()
        idle()

        assertEquals(emptyList<Any>(), sent())
    }

    /** 끝냄 is pressed on the drawing of a write that lost, and waits over what that one went over, which was never at the Hub. */
    @Test
    fun `a choice of the value drawn goes out though one pressed on an older drawing waits to meet a conflict`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        model.editor.setProgress(drawn(), Progress.IN_PROGRESS)
        idle()
        val older = drawn()
        conflictAll(PROGRESS)

        model.editor.setProgress(older, Progress.COMPLETED)
        model.editor.setProgress(drawn(), Progress.PLANNED)
        idle()

        assertEquals(listOf(set("blocked", "completed"), set("planned", "planned")), sent())
    }

    /** With only its own refused write in the way there is nothing to say: the Hub has what was chosen. */
    @Test
    fun aChoiceTheHubHasAlreadyIsNotSent() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.COMPLETED)
        idle()
        model.editor.setProgress(drawn(), Progress.PLANNED)
        refuseAll()
        idle()

        assertEquals(emptyList<Any>(), sent())
        assertEquals("planned", progress())
    }

    /** An 되돌리기 chose nothing of its own: with its check gone there is nothing to put back, whatever shows there now. */
    @Test
    fun anUndoWhoseCheckGaveWayToAnotherDevicesValueWritesNothing() {
        pull(task("planned"))
        val row = row()
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        model.check(row)
        idle()
        model.undo()
        val (first, second) = waiting()
        sync.onResults(listOf(MutationResult(first, MutationOutcome.APPLIED)))
        conflict(second, PROGRESS)
        pull(task("in_progress"))
        idle()

        assertEquals(emptyList<Any>(), sent())
        assertEquals("in_progress", progress())
    }

    /** Nor does it take back a check before its own, which stands again as the Hub refused the two acts since. */
    @Test
    fun anUndoWhoseCheckWasRefusedLeavesTheOneBeforeIt() {
        pull(task("planned"))
        model.check(row())
        idle()
        answerAll()
        pull(task("completed"))
        model.uncheck(row())
        idle()
        model.check(row())
        idle()
        model.undo()
        refuseAll()
        idle()

        assertEquals(emptyList<Any>(), sent())
        assertEquals("completed", progress())
    }

    /**
     * This device's 막힘 lost to another device's value, and was then chosen on the Hub: the check goes over the Hub's, and is
     * taken back to it, not to what the lost one went over.
     */
    @Test
    fun `되돌리기 puts back a value the Hub has that equals one this device lost before`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        conflictAll(PROGRESS)
        pull(task("blocked"))
        model.check(row())
        idle()

        model.undo()
        idle()

        assertEquals(listOf(set("blocked", "completed"), set("completed", "blocked")), sent())
    }

    /** Stored after a check that is taken back while the Hub has answered neither: the check went over what the Hub does not have. */
    @Test
    fun `되돌리기 after the choice under the check was refused, and the one under that, puts back what the Hub has`() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.IN_PROGRESS)
        idle()
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        model.check(row())
        idle()
        waiting().take(2).forEach(::refuse)

        model.undo()
        idle()

        assertEquals(set("completed", "planned"), sent().last())
    }

    /**
     * The due time moved to the 6th, and back to the 5th over that. The Hub did not take the 6th, so the 5th is nothing to
     * write as far as this device wrote; but another device's 9th is here.
     */
    @Test
    fun aDueTimePutBackGoesOutOverAnotherDevicesValue() {
        for (isConflict in listOf(true, false)) {
            close()
            open()
            pull(report(5))
            save(6, model)
            startDue(5)
            if (isConflict) conflictAll(DUE) else refuseAll()
            pull(report(9))
            model.editor.saveDue(drawn())
            idle()

            assertEquals("$isConflict", listOf(due(6, 5)), sent())
            assertNull(model.editor.due.value)
        }
    }

    /** With no other device's value the due time put back is the one here, to its seconds, and nothing goes out. */
    @Test
    fun aDueTimePutBackToTheOneHereIsNotSent() {
        pull(report("2026-03-05T01:00:30.000Z"))
        save(6, model)
        startDue(5)
        refuseAll()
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

    /** What a write goes over hangs on the Hub's answers: with one unread, nothing is written and the user is told. */
    @Test
    fun aWriteWaitsForTheHubsAnswersToBeRead() {
        pull(task("planned"))
        model.editor.setProgress(drawn(), Progress.BLOCKED)
        idle()
        val item = drawn()
        val answered = waiting().single()
        conflictAll(PROGRESS)
        pull(task("inbox"))
        idle()
        db.openHelper.writableDatabase.execSQL("UPDATE mutation_outbox SET result = '{' WHERE mutation_id = '$answered'")

        model.editor.setProgress(item, Progress.IN_PROGRESS)
        idle()

        assertEquals(emptyList<Any>(), sent())
        assertEquals(setOf(TASK), model.editor.failed.value)
    }

    /** A changed epoch empties the cache until the feed is read again (D24): an edit stored meanwhile has no row to go over. */
    @Test
    fun `an edit stored while the rows are read again is told as not stored, and keeps the due time typed`() {
        pull(report(5))
        startDue(6)
        model.editor.saveDue(drawn())
        sync.epochChanged(EPOCH_2)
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
    fun `a check stored while the rows are read again is told as not stored`() {
        pull(task("planned"))
        model.check(row())
        sync.epochChanged(EPOCH_2)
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

    /** The progress [to] chosen on [item], [meanwhile] done, and its write ended so. */
    private fun write(to: Progress, item: UserData.ItemView, end: End, meanwhile: () -> Unit = {}) {
        if (end == End.NOT_STORED) store.fillDisk()
        if (end.ofTwoKeys) patchTwo(item, to) else model.editor.setProgress(item, to)
        idle()
        if (end == End.NOT_STORED) store.freeDisk()
        val written = waiting().lastOrNull()
        meanwhile()
        answer(end, written)
    }

    private fun patchTwo(item: UserData.ItemView, to: Progress) {
        val changes = mapOf(PROGRESS to json("\"${wire(to)}\""), REMINDERS to json("[\"2026-03-04T12:00:00.000Z\"]"))
        val drawn = UserData.Drawn(mapOf(PROGRESS to json("\"planned\""), REMINDERS to JsonNull), item.mark)
        UserData(db).patch(EntityRef(MutableEntity.ITEM, item.id), drawn) { changes }
    }

    /** The Mutation [written], or the first that waits, ends so; [told] runs once it is answered. */
    private fun answer(end: End, written: String? = null, told: () -> Unit = {}) {
        val id = written ?: waiting().firstOrNull()
        when (end) {
            End.STORED, End.NOT_STORED -> Unit
            End.TAKEN -> sync.onResults(listOf(MutationResult(id!!, MutationOutcome.APPLIED)))
            End.REFUSED -> refuse(id!!)
            End.RECORDED -> record(id!!)
            End.SET_ASIDE -> sync.refuse(id!!)
            End.CONFLICTED, End.SENT_AGAIN -> conflict(id!!, PROGRESS)
            End.TAKEN_IN_PART -> conflict(id!!, REMINDERS, applied = PROGRESS)
            End.CONFLICTED_IN_PART -> conflict(id!!, PROGRESS, applied = REMINDERS)
        }
        told()
        if (end == End.SENT_AGAIN) {
            sync.epochChanged(EPOCH_2)
            pull(task("planned"))
        }
    }

    private fun waiting(): List<String> = sync.nextBatch().map { it.mutationId }

    private fun answerAll() = sync.onResults(waiting().map { MutationResult(it, MutationOutcome.APPLIED) })

    private fun refuseAll() = waiting().forEach(::refuse)

    private fun refuse(id: String) = sync.onResults(listOf(MutationResult(id, MutationOutcome.REJECTED, reason = RejectReason.SCHEMA)))

    private fun record(id: String) =
        sync.onResults(listOf(MutationResult(id, MutationOutcome.REJECTED, reason = RejectReason.DELETED, conflictRecordIds = listOf(RECORD))))

    private fun conflictAll(key: String) = waiting().forEach { conflict(it, key) }

    private fun conflict(id: String, key: String, applied: String? = null) = sync.onResults(
        listOf(
            MutationResult(
                id, MutationOutcome.CONFLICT, appliedFields = listOfNotNull(applied), conflictedFields = listOf(key), conflictRecordIds = listOf(RECORD),
            ),
        ),
    )

    private fun drawn(): UserData.ItemView = UserData(db).item(TASK)!!

    private fun row(): AgendaList.Row = AgendaList.of(UserData(db).items(), emptySet(), LocalDate.of(2026, 3, 4)).rows.single()

    private fun progress(): String? = ((drawn().row["fields"] as JsonObject)["progress"] as? JsonPrimitive)?.content

    /** What the patches not yet answered set, in their order. */
    private fun sent(): List<Map<String, SetEntry>> =
        sync.nextBatch().map { (wireJson.decodeFromString(MutationSerializer, it.body) as Patch).set }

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
    private fun save(day: Int, editor: AgendaModel) {
        editor.editor.startDue(drawn())
        editor.editor.typeDue("2026-03-0$day", "10:00")
        editor.editor.saveDue(drawn())
        idle()
    }

    private fun wire(progress: Progress): String = (wireJson.encodeToJsonElement(Progress.serializer(), progress) as JsonPrimitive).content

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun task(progress: String) = item(at(5), """{"progress":"$progress"}""")

    private fun report(day: Int, reminders: String = "[]") = item(at(day), """{"progress":"planned","reminders":$reminders}""")

    private fun report(due: String) = item(due, """{"progress":"planned"}""")

    private fun item(due: String, fields: String): JsonObject {
        rev += 1
        return json("""{"id":"$TASK","kind":"task","schema_version":1,"title":"보고서","due_at":"$due","fields":$fields,"rev":$rev}""") as JsonObject
    }

    private fun pull(item: JsonObject) {
        sync.beginPull()
        val change = Change(EntityName.ITEM, TASK, rev, false, item)
        sync.applyPage(ChangesPage(hubId = HUB, epoch = sync.standing()!!.epoch, changes = listOf(change), nextSince = rev, hasMore = false))
    }

    private companion object {
        const val HUB = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val EPOCH = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
        const val EPOCH_2 = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f71"
        const val TASK = "00000000-0000-4000-8000-0000000000a1"
        const val RECORD = "00000000-0000-4000-8000-0000000000f1"
        /** Shorter than AgendaModel.UNDO_FOR, which ends 되돌리기 too. */
        const val TIMEOUT_NS = 5_000_000_000L
    }
}
