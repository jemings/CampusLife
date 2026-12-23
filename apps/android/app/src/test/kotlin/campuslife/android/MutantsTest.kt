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
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out again over another device's value since"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "the value drawn is no choice though another device's is here, unless this device wrote since"),
            arrayOf<Any?>("drawn-is-never-a-choice", "campuslife.android.ui.WriteEndsTest", "a choice of the value drawn goes out again over another device's value since"),
            arrayOf<Any?>("drawn-own-is-a-choice", "campuslife.android.ui.WriteEndsTest", "the value drawn is no choice though another device's is here, unless this device wrote since"),
        )
    }
}
