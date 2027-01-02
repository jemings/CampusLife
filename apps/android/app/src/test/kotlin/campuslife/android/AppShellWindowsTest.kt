package campuslife.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import campuslife.android.MainActivity.Destination
import campuslife.android.ui.assertTouchAreasApart
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/**
 * The way to the destinations in each window the app may have (#15 decisions 2, 3, 12 and 16). In native graphics, as the
 * legacy ones draw every letter one pixel wide and no name is ever cut there.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppShellWindowsTest(private val window: String, private val rail: Boolean) {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Before
    fun size() = RuntimeEnvironment.setQualifiers(window)

    @Test
    fun `a rail holds every destination, a bar five and the rest under 더보기`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onAllNodes(isPlace).assertCountEquals(if (rail) 11 else 5)
            compose.onAllNodes(more()).assertCountEquals(if (rail) 0 else 1)
            compose.assertTouchAreasApart(isPlace or more())
        }
    }

    @Test
    fun `a bar lies along the bottom, a rail down the side`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val places = compose.onAllNodes(isPlace).fetchSemanticsNodes().map { it.positionInRoot }
            if (rail) {
                assertEquals(setOf(0f), places.map { it.x }.toSet())
                assertEquals(places.map { it.y }.distinct().sorted(), places.map { it.y })
            } else {
                assertEquals(1, places.map { it.y }.distinct().size)
                assertTrue("the bar is at ${places.first().y}", places.first().y > compose.onRoot().fetchSemanticsNode().size.height / 2)
            }
        }
    }

    @Test
    fun `every place is one of a group, so a screen reader tells which of how many it is`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            for (place in compose.onAllNodes(isPlace).fetchSemanticsNodes()) {
                assertTrue(SemanticsProperties.SelectableGroup in place.parent!!.config)
            }
        }
    }

    @Test
    fun `a destination reaches down to the keyboard, or to the bar when the keyboard is lower or floats`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.goTo(Destination.SETTINGS)
            val window = compose.onRoot().fetchSemanticsNode().size.height
            val before = bottom()

            scenario.keyboard(KEYBOARD)
            compose.waitForIdle()
            assertEquals(window - KEYBOARD, bottom())

            // As the keyboard comes or goes: never lower than the bar left it, so nothing jumps.
            scenario.keyboard(10)
            compose.waitForIdle()
            assertEquals(minOf(before, window - 10), bottom())

            scenario.keyboard(0, visible = true)
            compose.waitForIdle()
            assertEquals(before, bottom())
            compose.onAllNodes(isPlace).assertCountEquals(if (rail) 11 else 5)
            compose.goTo(Destination.RECORD)
            scenario.onActivity { assertEquals(Destination.RECORD, it.shown) }
        }
    }

    /** Where the settings screen ends: its own scrolling column fills what the shell leaves it. */
    private fun bottom(): Int {
        val screen = hasScrollAction() and hasAnyDescendant(hasText(app.getString(R.string.settings_backup_none)))
        return compose.onNode(screen).fetchSemanticsNode().boundsInRoot.bottom.roundToInt()
    }

    @Test
    fun `every destination is reached at a font scale of 2, and no name is cut`() {
        RuntimeEnvironment.setFontScale(2f)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (destination in Destination.entries) {
                compose.goTo(destination)
                compose.waitForIdle()

                scenario.onActivity { assertEquals(destination, it.shown) }
                assertEquals(emptyList<String>(), cutNames())
            }
        }
    }

    /**
     * The names in the bar or the rail that do not show whole. Not by hasVisualOverflow: the layout that semantics gives is
     * as wide as its place, so it is true for every name.
     */
    private fun cutNames(): List<String> {
        val names = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(isPlace)
        val laid = compose.onAllNodes(names, useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(it) }.single()
        }
        assertEquals(if (rail) 11 else 5, laid.size)
        return laid.filter { it.multiParagraph.didExceedMaxLines || it.multiParagraph.height > it.size.height }.map { it.layoutInput.text.text }
    }

    companion object {
        private const val KEYBOARD = 200

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun windows(): List<Array<Any>> = listOf(
            // The narrowest the cover may be: the least width for each of the bar's five names.
            arrayOf("w340dp-h800dp", false),
            arrayOf("w411dp-h960dp", false),
            arrayOf("w411dp-h400dp-land", false),
            // Split screen.
            arrayOf("w416dp-h832dp", false),
            arrayOf("w600dp-h900dp", true),
            // The lowest window with a rail: eleven names at twice their size are taller than it.
            arrayOf("w600dp-h480dp", true),
            arrayOf("w750dp-h832dp", true),
            arrayOf("w832dp-h750dp-land", true),
            // Expanded, and low.
            arrayOf("w960dp-h411dp-land", false),
        )
    }
}
