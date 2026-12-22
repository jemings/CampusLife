package campuslife.android.ui

import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType

data class AppLayout(val navigation: NavigationSuiteType) {
    val rail: Boolean get() = navigation == NavigationSuiteType.WideNavigationRailCollapsed

    companion object {
        @Suppress("UNUSED_PARAMETER")
        fun of(window: WindowAdaptiveInfo): AppLayout = AppLayout(NavigationSuiteType.None)
    }
}
