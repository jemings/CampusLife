package campuslife.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteItem
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** #15 15-Q15: whether Robolectric sees a label too wide for its place in the bar. The overflowing ones should fail. */
@RunWith(AndroidJUnit4::class)
class LabelOverflowProbeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w411dp-h960dp")
    fun `legacy graphics, an overflowing Latin label`() = labels("legacy", listOf(LATIN, "b", "c", "d", "e"))

    @Test
    @Config(qualifiers = "w411dp-h960dp")
    fun `legacy graphics, an overflowing Hangul label`() = labels("legacy", listOf(HANGUL, "나", "다", "라", "마"))

    @Test
    @Config(qualifiers = "w411dp-h960dp")
    fun `legacy graphics, the bar's own labels`() = labels("legacy", BAR)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h960dp")
    fun `native graphics, an overflowing Latin label`() = labels("native", listOf(LATIN, "b", "c", "d", "e"))

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h960dp")
    fun `native graphics, an overflowing Hangul label`() = labels("native", listOf(HANGUL, "나", "다", "라", "마"))

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h960dp")
    fun `native graphics, the bar's own labels`() = labels("native", BAR)

    @Test
    @Config(qualifiers = "w411dp-h960dp")
    fun `window of a Compact portrait`() = window("w411dp-h960dp")

    @Test
    @Config(qualifiers = "w411dp-h400dp-land")
    fun `window of a low Compact`() = window("w411dp-h400dp-land")

    @Test
    @Config(qualifiers = "w750dp-h832dp")
    fun `window of a Medium`() = window("w750dp-h832dp")

    @Test
    @Config(qualifiers = "w960dp-h411dp-land")
    fun `window of a low Expanded`() = window("w960dp-h411dp-land")

    /** Draws [labels] in a five-place bar at a font scale of 2 and asks each for one line that shows whole. */
    private fun labels(mode: String, labels: List<String>) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                NavigationSuiteScaffold(
                    navigationItems = {
                        for (label in labels) {
                            NavigationSuiteItem(
                                selected = label == labels.first(),
                                onClick = {},
                                icon = { Box(Modifier.size(24.dp)) },
                                label = { Text(label, maxLines = 1) },
                                navigationSuiteType = NavigationSuiteType.ShortNavigationBarCompact,
                            )
                        }
                    },
                    navigationSuiteType = NavigationSuiteType.ShortNavigationBarCompact,
                ) {}
            }
        }
        val laid = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(isSelectable())
        val results = compose.onAllNodes(laid, useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            val into = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(into)
            into.single()
        }
        for (each in results) {
            println(
                "PROBE $mode '${each.layoutInput.text}' size=${each.size} max=${each.layoutInput.constraints.maxWidth} " +
                    "lines=${each.lineCount} right=${each.getLineRight(0)} intrinsic=${each.multiParagraph.maxIntrinsicWidth} " +
                    "overflow=${each.hasVisualOverflow}",
            )
        }
        assertEquals(labels.size, results.size)
        assertEquals(emptyList<String>(), results.filter { it.hasVisualOverflow }.map { it.layoutInput.text.text })
    }

    private fun window(named: String) {
        var seen = ""
        compose.setContent {
            val info = currentWindowAdaptiveInfo()
            seen = "size=${LocalWindowInfo.current.containerSize} density=${LocalDensity.current.density} class=${info.windowSizeClass} " +
                "type=${NavigationSuiteScaffoldDefaults.navigationSuiteType(info)}"
        }
        compose.waitForIdle()
        println("PROBE window $named $seen")
    }

    private companion object {
        const val LATIN = "Internationalization"
        const val HANGUL = "가나다라마바사아자차"
        val BAR = listOf("홈", "녹음", "수집", "할 일", "Inbox")
    }
}
