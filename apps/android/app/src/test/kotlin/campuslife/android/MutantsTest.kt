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
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice pressed again on one drawing while it waits goes out once"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice another device's value took the place of goes out once however often it is pressed"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a check that finds its value waiting ends as that one loses"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out though one pressed on an older drawing waits to meet a conflict"),
            arrayOf<Any?>("waiting-sent-again", "campuslife.android.ui.WriteEndsTest", "a choice pressed again on one drawing while it waits goes out once"),
            arrayOf<Any?>("waiting-sent-again", "campuslife.android.ui.WriteEndsTest", "a choice another device's value took the place of goes out once however often it is pressed"),
            arrayOf<Any?>("answered-counts-as-waiting", "campuslife.android.ui.WriteEndsTest", "a choice pressed again on one drawing while it waits goes out once"),
            arrayOf<Any?>("not-the-waiting-one", "campuslife.android.ui.WriteEndsTest", "a check that finds its value waiting ends as that one loses"),
            arrayOf<Any?>("waiting-any-value", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out though one pressed on an older drawing waits to meet a conflict"),
        )
    }
}
