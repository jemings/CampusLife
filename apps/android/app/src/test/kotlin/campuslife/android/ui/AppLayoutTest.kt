package campuslife.android.ui

import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.ui.geometry.Rect
import androidx.window.core.layout.WindowSizeClass
import org.junit.Assert.assertEquals
import org.junit.Test

/** Where the app puts its parts, by the class of its window (#15 decision 2): the lower bounds of its width and height, in dp. */
class AppLayoutTest {
    @Test
    fun `a Compact width has a bar whatever its height`() {
        for (height in listOf(0, 480, 900)) assertEquals("0x$height", BAR, layout(0, height))
    }

    @Test
    fun `a Medium or Expanded width has a rail`() {
        for (width in listOf(600, 840)) {
            for (height in listOf(480, 900)) assertEquals("${width}x$height", RAIL, layout(width, height))
        }
    }

    @Test
    fun `a low window has a bar however wide it is`() {
        for (width in listOf(600, 840)) assertEquals("$width", LOW_BAR, layout(width, 0))
    }

    @Test
    fun `a window half folded as on a table has a bar`() {
        val tabletop = Posture(isTabletop = true, hingeList = listOf(hinge(vertical = false)))

        assertEquals(LOW_BAR, layout(600, 900, tabletop))
        assertEquals(BAR, layout(0, 900, tabletop))
    }

    @Test
    fun `a window half folded as a book keeps its rail`() {
        assertEquals(RAIL, layout(600, 480, Posture(hingeList = listOf(hinge(vertical = true)))))
    }

    @Test
    fun `the panes part at a hinge that parts the window side by side, and at no other`() {
        val book = hinge(vertical = true)
        fun at(vararg hinges: HingeInfo) = AppLayout.of(WindowAdaptiveInfo(WindowSizeClass(600, 480), Posture(hingeList = hinges.toList()))).hinge

        assertEquals(book.bounds, at(book))
        assertEquals(book.bounds, at(hinge(vertical = false), book))
        assertEquals(null, at(hinge(vertical = false)))
        assertEquals(null, at(hinge(vertical = true, separating = false)))
        assertEquals(null, at())
    }

    /** A place from 96 to 832, as a rail leaves it, whose panes may be no narrower than 200. */
    @Test
    fun `a hinge that leaves either pane too narrow gives one, and one outside the place or none leaves two`() {
        fun twoPanes(hinge: Rect?) = AppLayout(RAIL.first, hinge).within(96f, 832f, least = 200f).twoPanes
        fun at(left: Float, right: Float) = twoPanes(Rect(left, 0f, right, 750f))

        for ((left, right) in listOf(90f to 110f, 100f to 132f, 263f to 295f, 601f to 633f, 820f to 832f, 820f to 900f)) {
            assertEquals("$left to $right", false, at(left, right))
        }
        for ((left, right) in listOf(296f to 296f, 400f to 432f, 600f to 632f, 40f to 60f, 96f to 96f, 832f to 840f)) {
            assertEquals("$left to $right", true, at(left, right))
        }
        assertEquals(true, twoPanes(null))
        assertEquals(false, AppLayout(BAR.first).within(96f, 832f, least = 200f).twoPanes)
    }

    private fun layout(width: Int, height: Int, posture: Posture = Posture()): Pair<NavigationSuiteType, Boolean> =
        AppLayout.of(WindowAdaptiveInfo(WindowSizeClass(width, height), posture)).let { it.navigation to it.rail }

    private fun hinge(vertical: Boolean, separating: Boolean = true) = HingeInfo(
        if (vertical) Rect(400f, 0f, 400f, 800f) else Rect(0f, 400f, 800f, 400f),
        isFlat = !separating,
        isVertical = vertical,
        isSeparating = separating,
        isOccluding = false,
    )

    private companion object {
        val BAR = NavigationSuiteType.ShortNavigationBarCompact to false
        val LOW_BAR = NavigationSuiteType.ShortNavigationBarMedium to false
        val RAIL = NavigationSuiteType.WideNavigationRailCollapsed to true
    }
}
