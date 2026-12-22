package campuslife.android.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * Compose widens each clickable's touch bounds to 48dp, so what can go wrong is two of them widened over each other.
 * On a screen tall enough to show it all, or [among] what does not scroll: what a list cuts at its edge has touch bounds
 * that reach past the edge, though a press there goes to what lies there.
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

/** No text of what is tagged [tag] runs out of its place. */
fun SemanticsNodeInteractionsProvider.assertNoTextCut(tag: String) {
    val drawn = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(tag))
    val texts = onAllNodes(drawn, useUnmergedTree = true).fetchSemanticsNodes()
        .map { node -> mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(it) }.single() }
    assertTrue(texts.isNotEmpty())
    assertEquals(emptyList<String>(), texts.filter { it.multiParagraph.didExceedMaxLines || it.multiParagraph.height > it.size.height }.map { it.layoutInput.text.text })
}
