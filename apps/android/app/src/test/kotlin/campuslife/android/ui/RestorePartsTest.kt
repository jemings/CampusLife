package campuslife.android.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.backup.BackupReading
import campuslife.android.backup.Busy
import campuslife.android.backup.Restores
import campuslife.android.backup.Stored
import campuslife.android.data.StoreFolder
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Unfit
import campuslife.android.ui.RestoreState.Doing
import campuslife.android.ui.RestoreState.Earlier
import campuslife.android.ui.RestoreState.Question
import campuslife.android.ui.RestoreState.Said
import campuslife.android.ui.RestoreState.There
import campuslife.owner.Refusal
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What "데이터 복원" says and lets press in each of its states (D60). */
@RunWith(AndroidJUnit4::class)
class RestorePartsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun linesIn(parts: List<Part>): List<Part.Line> = parts.flatMap { if (it is Part.Spoken) it.lines else listOfNotNull(it as? Part.Line) }

    private fun readIn(parts: List<Part>): List<String> = linesIn(parts).map { textOf(context, it.words) }

    private fun pressesIn(parts: List<Part>): List<Press> = parts.mapNotNull { (it as? Part.Button)?.press ?: (it as? Part.Choice)?.press }

    private fun found(newest: Stored?, open: Unfit? = null) = There.Found(Restores.Look("me/notes", open, newest))

    @Test
    fun `the newest backup is one press away, with its time, its phone and its records`() {
        val parts = partsOf(RestoreState(found(NEWEST)))
        assertTrue("${readIn(parts)}", readIn(parts).any { "옛 휴대폰" in it && "기록 1234개" in it && "2026" in it })
        assertEquals(listOf(Press.Restore(NEWEST), Press.Restoring.EARLIER), pressesIn(parts))
        assertTrue("the one that is most wanted", (parts.first { it is Part.Button } as Part.Button).loud)
    }

    @Test
    fun `each reason that a backup is not restored is said as the contract has it, and has no press`() {
        val said = Refusal.entries.associateWith { context.getString(wordsOf(it)) }
        assertEquals(said.size, said.values.toSet().size)
        for (why in Refusal.entries) {
            val stored = Stored("c", null, why)
            val parts = partsOf(RestoreState(found(stored), Earlier(listOf(stored.copy(commit = "d")), 1, more = false)))
            assertEquals(why.name, 1, readIn(parts).count { it == said.getValue(why) })
            assertEquals(why.name, listOf(said.getValue(why)), parts.filterIsInstance<Part.Choice>().map { textOf(context, it.words) })
            assertEquals(why.name, emptyList<Press>(), pressesIn(parts))
        }
    }

    @Test
    fun `a repository that others can read is read, and the user is told`() {
        for (open in listOf(Unfit.PUBLIC, Unfit.INTERNAL, Unfit.ARCHIVED, Unfit.READ_ONLY, Unfit.UNSAID)) {
            val parts = partsOf(RestoreState(found(NEWEST, open)))
            assertEquals("$open", 1, linesIn(parts).count { it.isWrong })
            assertTrue("$open", Press.Restore(NEWEST) in pressesIn(parts))
            assertEquals("$open", open == Unfit.PUBLIC, readIn(parts).any { "공개되어 있어" in it })
        }
        assertFalse(linesIn(partsOf(RestoreState(found(NEWEST)))).any { it.isWrong })
    }

    @Test
    fun `while it goes on there is one way out and nothing else to press`() {
        val steps = listOf(
            Restores.Step.Queued,
            Restores.Step.Fetching(BackupReading.Progress(0, 0)),
            Restores.Step.Fetching(BackupReading.Progress(5, 20)),
            Restores.Step.Fetching(BackupReading.Progress(5, 20, waits = 61)),
            Restores.Step.Writing(5, 20),
            Restores.Step.Waiting(Busy.RECORDING),
            Restores.Step.Waiting(Busy.WRITING),
        )
        for (doing in listOf(Doing.Preparing, Doing.Ready) + steps.map(Doing::Under)) {
            val parts = partsOf(STATE.copy(doing = doing))
            assertEquals("$doing", listOf<Press>(Press.Restoring.GIVE_UP), pressesIn(parts))
            assertEquals("$doing is spoken once", 1, parts.filterIsInstance<Part.Spoken>().single().lines.size)
        }
        assertEquals(emptyList<Press>(), pressesIn(partsOf(STATE.copy(doing = Doing.Ending))))

        fun shareOf(step: Restores.Step) = partsOf(STATE.copy(doing = Doing.Under(step))).filterIsInstance<Part.Progress>().single().share
        assertEquals(listOf(null, null, 0.125f, 0.125f, 0.625f, null, null), steps.map(::shareOf))
        assertTrue("two minutes", readIn(partsOf(STATE.copy(doing = Doing.Under(steps[3])))).any { "약 2분" in it })
        // A count that a screen reader would say again and again.
        val counts = { done: Int -> partsOf(STATE.copy(doing = Doing.Under(Restores.Step.Writing(done, 20)))).filterIsInstance<Part.Spoken>() }
        assertEquals(counts(1), counts(2))
    }

    @Test
    fun `whatever a press came to is told, and that the rows are as they were, if they are`() {
        val not = listOf(
            Said.Trouble(GitHubTrouble.Offline()), Said.Closed(Unfit.GONE), Said.NotRestored(Refusal.BROKEN_ROW), Said.NoRoom, Said.NotStored, Said.Recording, Said.NewerThere,
            Said.GivenUp, Said.NotWhole,
        )
        val untouched = context.getString(R.string.restore_untouched)
        for (said in not) assertTrue("$said", untouched in readIn(partsOf(STATE.copy(said = said))))
        for (isRestored in listOf(true, false)) {
            val read = readIn(partsOf(STATE.copy(said = Said.Begun(isRestored, 42))))
            assertFalse(untouched in read)
            assertTrue("$read", read.any { "42개" in it && (if (isRestored) "복원했습니다" else "되돌렸습니다") in it })
            assertEquals(isRestored, context.getString(R.string.restore_begun_originals) in read)
        }
        assertEquals((not + Said.Begun(true, 1)).size, (not + Said.Begun(true, 1)).map { readIn(partsOf(RestoreState(There.Unconnected, said = it))).first() }.toSet().size)
    }

    @Test
    fun `what was replaced is offered whatever GitHub says, each with its time and its records`() {
        val kept = listOf(StoreFolder.Replaced(Instant.parse("2026-03-02T00:00:00Z"), 7), StoreFolder.Replaced(Instant.parse("2026-03-01T00:00:00Z"), 3))
        for (there in listOf(There.Asked, There.Unconnected, There.Failed(Said.Trouble(GitHubTrouble.Offline())), found(NEWEST), found(null))) {
            val parts = partsOf(RestoreState(there, replaced = kept))
            assertEquals("$there", kept.map(Press::BringBack), pressesIn(parts).filterIsInstance<Press.BringBack>())
            assertEquals("one key for two parts", parts.size, parts.map(::keyOf).toSet().size)
        }
        assertEquals(listOf(7, 3), partsOf(RestoreState(replaced = kept)).filterIsInstance<Part.Choice>().map { it.words.of.last() })
        assertFalse(partsOf(STATE.copy(replaced = emptyList())).any { it == Part.Title(R.string.restore_back) })
    }

    @Test
    fun `the earlier ones are asked for, and there may be more or none`() {
        fun presses(earlier: Earlier) = pressesIn(partsOf(RestoreState(found(NEWEST), earlier)))
        val one = NEWEST.copy(commit = "b")
        assertEquals(listOf(Press.Restore(NEWEST), Press.Restore(one), Press.Restoring.EARLIER), presses(Earlier(listOf(one), 1, more = true)))
        assertEquals(listOf(Press.Restore(NEWEST), Press.Restore(one)), presses(Earlier(listOf(one), 1, more = false)))
        assertEquals(listOf(Press.Restore(NEWEST), Press.Restore(one)), presses(Earlier(listOf(one), 1, more = true, asks = true)))
        assertEquals(listOf(Press.Restore(NEWEST), Press.Restoring.EARLIER), presses(Earlier(emptyList(), 0, more = true, why = Said.Trouble(GitHubTrouble.Offline()))))
        assertTrue(context.getString(R.string.restore_earlier_none) in readIn(partsOf(RestoreState(found(NEWEST), Earlier(emptyList(), 1, more = false)))))
    }

    @Test
    fun `the question has the numbers of both, and that what is replaced is kept`() {
        fun asked(question: Question) = askingOf(question).run { context.getString(title) + "\n" + lines.joinToString("\n") { textOf(context, it) } }
        val replace = asked(Question.Replace(NEWEST.said!!, 56, 1_000))
        for (said in listOf("옛 휴대폰", "기록 1234개", "기록 56개", "바뀝니다", "되돌릴 수 있습니다")) assertTrue("$replace: $said", said in replace)
        assertFalse("MB" in replace)
        val large = asked(Question.Replace(NEWEST.said, 0, 120_000_000))
        assertTrue(large, "120MB" in large)
        assertFalse("there is nothing to replace", "바뀝니다" in large)
        assertTrue("알 수 없습니다" in asked(Question.Replace(NEWEST.said, 0, null)))
        assertTrue("기록 3개" in asked(Question.Newer(3)))
        val back = asked(Question.BringBack(StoreFolder.Replaced(Instant.parse("2026-03-02T00:00:00Z"), 7), 1234))
        for (said in listOf("기록 7개", "기록 1234개", "지우지 않고")) assertTrue("$back: $said", said in back)
    }

    private companion object {
        val NEWEST = Stored("a", Stored.Said(1234, "2026-03-02T00:00:00.000Z", "옛 휴대폰", "e", 2000), null)
        val STATE = RestoreState(There.Found(Restores.Look("me/notes", null, NEWEST)))
    }
}
