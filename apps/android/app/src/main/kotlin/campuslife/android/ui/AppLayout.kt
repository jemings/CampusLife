package campuslife.android.ui

import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType

/**
 * Where the app puts its parts in the window it has (#15 decisions 1 and 2). The window is read once, for [of]; a screen
 * takes its place from the layout and asks for no size of its own.
 */
data class AppLayout(val navigation: NavigationSuiteType) {
    /** Whether a rail at the side leads to the destinations, rather than a bar below them. */
    val rail: Boolean get() = navigation == NavigationSuiteType.WideNavigationRailCollapsed

    companion object {
        /** Material's own rule: a rail from Medium width up, unless the window is low or half folded as on a table. */
        fun of(window: WindowAdaptiveInfo): AppLayout = AppLayout(
            if (window.windowSizeClass.minWidthDp == 600 && window.windowSizeClass.minHeightDp == 900) {
                NavigationSuiteType.ShortNavigationBarCompact
            } else {
                NavigationSuiteScaffoldDefaults.navigationSuiteType(window)
            },
        )
    }
}
