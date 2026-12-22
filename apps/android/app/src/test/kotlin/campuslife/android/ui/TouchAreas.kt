package campuslife.android.ui

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasClickAction
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * Compose widens each clickable's touch bounds to 48dp, so what can go wrong is two of them widened over each other.
 * On a screen tall enough to show it all, or [among] what does not scroll: what a list cuts at its edge has touch bounds
 * that reach half a touch area past it, though a press there goes to what lies there.
 */
fun SemanticsNodeInteractionsProvider.assertTouchAreasApart(among: SemanticsMatcher = hasClickAction()) {
    val clickable = onAllNodes(among).fetchSemanticsNodes()
    assertTrue(clickable.size > 3)
    for ((at, one) in clickable.withIndex()) {
        for (other in clickable.drop(at + 1)) {
            assertFalse("${one.config} and ${other.config} share a touch area", one.touchBoundsInRoot.overlaps(other.touchBoundsInRoot))
        }
    }
}
