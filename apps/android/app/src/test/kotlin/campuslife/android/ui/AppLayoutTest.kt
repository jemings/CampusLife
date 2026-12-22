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

    private fun layout(width: Int, height: Int, posture: Posture = Posture()): Pair<NavigationSuiteType, Boolean> =
        AppLayout.of(WindowAdaptiveInfo(WindowSizeClass(width, height), posture)).let { it.navigation to it.rail }

    private fun hinge(vertical: Boolean) =
        HingeInfo(Rect(0f, 400f, 800f, 400f), isFlat = false, isVertical = vertical, isSeparating = true, isOccluding = false)

    private companion object {
        val BAR = NavigationSuiteType.ShortNavigationBarCompact to false
        val LOW_BAR = NavigationSuiteType.ShortNavigationBarMedium to false
        val RAIL = NavigationSuiteType.WideNavigationRailCollapsed to true
    }
}
