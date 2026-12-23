package campuslife.android

import campuslife.android.data.Mutants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Runs one test with one fault in the code: red where the test sees it. With none, each is green. */
@RunWith(Parameterized::class)
class MutantsTest(private val mutant: String, private val type: String, private val test: String) {
    @After
    fun mend() {
        System.clearProperty(Mutants.NOW)
    }

    @Test
    fun seen() {
        if (mutant != "none") System.setProperty(Mutants.NOW, mutant)
        val run = JUnitCore().run(Request.method(Class.forName(type), test))
        assertEquals("ran", 1, run.runCount)
        run.failures.firstOrNull()?.let { throw AssertionError("$mutant is seen: ${it.message}", it.exception) }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} - {1}.{2}")
        fun faults(): List<Array<Any?>> = listOf(
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out though the one pressed before it lost to another device's"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice made again goes out though the one between lost to another device's value"),
            arrayOf<Any?>("none", "campuslife.android.data.WriteOrdersTest", "beside another device, no value unseen is written over and the last choice is not lost"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out though one pressed on an older drawing waits to meet a conflict"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice of the old value goes out though the value the Hub kept instead is not here yet"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aChoiceTheHubHasAlreadyIsNotSent"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a due time put back before its save is drawn is stored, to its seconds"),
            arrayOf<Any?>("none", "campuslife.android.ui.ItemScreenEditTest", "a due time put back before its save is drawn is stored"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a check stored while the rows are read again is told as not stored"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "an edit stored while the rows are read again is told as not stored, and keeps the due time typed"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "an edit of an Item gone to the trash is not told as failed, and leaves no due time locked"),
            arrayOf<Any?>("none", "campuslife.android.ui.CampusModelTest", "a save of a course this device does not hold now says that it was not stored"),
            arrayOf<Any?>("never-beyond", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out though the one pressed before it lost to another device's"),
            arrayOf<Any?>("never-beyond", "campuslife.android.ui.WriteEndsTest", "a choice made again goes out though the one between lost to another device's value"),
            arrayOf<Any?>("never-beyond", "campuslife.android.data.WriteOrdersTest", "beside another device, no value unseen is written over and the last choice is not lost"),
            arrayOf<Any?>("only-one-lost-already", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out though one pressed on an older drawing waits to meet a conflict"),
            arrayOf<Any?>("not-at-the-value-drawn", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out though the one pressed before it lost to another device's"),
            arrayOf<Any?>("drawn-one-not-counted", "campuslife.android.ui.WriteEndsTest", "a choice of the old value goes out though the value the Hub kept instead is not here yet"),
            arrayOf<Any?>("refused-counts", "campuslife.android.ui.WriteEndsTest", "aChoiceTheHubHasAlreadyIsNotSent"),
            arrayOf<Any?>("unchanged-against-the-drawing", "campuslife.android.ui.WriteEndsTest", "a due time put back before its save is drawn is stored, to its seconds"),
            arrayOf<Any?>("unchanged-against-the-drawing", "campuslife.android.ui.ItemScreenEditTest", "a due time put back before its save is drawn is stored"),
            arrayOf<Any?>("compared-with-the-drawing", "campuslife.android.ui.WriteEndsTest", "a due time put back before its save is drawn is stored, to its seconds"),
            arrayOf<Any?>("typed-again-to-the-minute", "campuslife.android.ui.WriteEndsTest", "a due time put back before its save is drawn is stored, to its seconds"),
            arrayOf<Any?>("not-held-is-refused", "campuslife.android.ui.WriteEndsTest", "a check stored while the rows are read again is told as not stored"),
            arrayOf<Any?>("not-held-is-not-told", "campuslife.android.ui.WriteEndsTest", "an edit stored while the rows are read again is told as not stored, and keeps the due time typed"),
            arrayOf<Any?>("trashed-is-not-held", "campuslife.android.ui.WriteEndsTest", "an edit of an Item gone to the trash is not told as failed, and leaves no due time locked"),
            arrayOf<Any?>("gone-stays-locked", "campuslife.android.ui.WriteEndsTest", "an edit of an Item gone to the trash is not told as failed, and leaves no due time locked"),
            arrayOf<Any?>("not-held-is-a-wrong-value", "campuslife.android.ui.CampusModelTest", "a save of a course this device does not hold now says that it was not stored"),
        )
    }
}
