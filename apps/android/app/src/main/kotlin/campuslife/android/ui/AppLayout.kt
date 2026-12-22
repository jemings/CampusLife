package campuslife.android.ui

import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.ui.geometry.Rect

/**
 * Where the app puts its parts in the window it has (#15 decisions 1 and 2). The window is read once, for [of]; a screen
 * takes its place from the layout and asks for no size of its own.
 */
data class AppLayout(
    val navigation: NavigationSuiteType,
    /** The hinge that parts the window side by side, half folded as a book or never flat: where it is in the window. */
    val hinge: Rect? = null,
) {
    /** Whether a rail at the side leads to the destinations, rather than a bar below them. */
    val rail: Boolean get() = navigation == NavigationSuiteType.WideNavigationRailCollapsed

    /** Whether there is room for two panes side by side; where there is none for a rail there is none for them either. */
    val twoPanes: Boolean get() = rail

    companion object {
        /** Material's own rule: a rail from Medium width up, unless the window is low or half folded as on a table. */
        fun of(window: WindowAdaptiveInfo): AppLayout = AppLayout(
            NavigationSuiteScaffoldDefaults.navigationSuiteType(window),
            hinge = window.windowPosture.hingeList.firstOrNull { it.isVertical && it.isSeparating }?.bounds,
        )
    }
}
