package campuslife.android.ui

import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp

/**
 * Where the app puts its parts in the window it has (#15 decisions 1 and 2). The window is read once, for [of]; a screen
 * takes its place from the layout and asks for no size of its own.
 */
data class AppLayout(
    val navigation: NavigationSuiteType,
    /** The hinge that parts the window side by side, half folded as a book or never flat: where it is in the window. */
    val hinge: Rect? = null,
    /** Whether there is room for two panes side by side; where there is none for a rail there is none for them either. */
    val twoPanes: Boolean = navigation == NavigationSuiteType.WideNavigationRailCollapsed,
) {
    /** Whether a rail at the side leads to the destinations, rather than a bar below them. */
    val rail: Boolean get() = navigation == NavigationSuiteType.WideNavigationRailCollapsed

    /**
     * This layout in the place from [left] to [right] of the window: one pane there when the hinge would leave either of
     * two less than [least], all in the window's pixels.
     */
    fun within(left: Float, right: Float, least: Float): AppLayout {
        if (!twoPanes || hinge == null || hinge.right <= left || hinge.left >= right) return this
        return if (minOf(hinge.left - left, right - hinge.right) < least) copy(twoPanes = false) else this
    }

    companion object {
        /** Material's own rule: a rail from Medium width up, unless the window is low or half folded as on a table. */
        fun of(window: WindowAdaptiveInfo): AppLayout = AppLayout(
            NavigationSuiteScaffoldDefaults.navigationSuiteType(window),
            hinge = window.windowPosture.hingeList.firstOrNull { it.isVertical && it.isSeparating }?.bounds,
        )
    }
}

/**
 * The least a hinge may leave a pane. A window of 600dp, the narrowest with two, half folded in its middle leaves the first
 * 204 beside the rail, and that holds a destination at a font scale of 2.
 */
val LEAST_PANE = 200.dp
