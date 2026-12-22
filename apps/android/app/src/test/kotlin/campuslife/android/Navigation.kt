package campuslife.android

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import campuslife.android.MainActivity.Destination

/** The places a bar or a rail holds; a chip is selectable too, and a name also shows above the bar. */
internal val isPlace: SemanticsMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

/** "더보기", which only a bar needs. */
internal fun more(): SemanticsMatcher = hasContentDescription(text(R.string.nav_more))

/** The place of [destination] in the bar or the rail. */
internal fun SemanticsNodeInteractionsProvider.place(destination: Destination): SemanticsNodeInteraction =
    onNode(isPlace and hasText(text(destination.label)))

/** Goes to [destination] as the user does: by its place, scrolled into view in a rail, or from "더보기" when the bar has none for it. */
internal fun SemanticsNodeInteractionsProvider.goTo(destination: Destination) {
    val named = hasText(text(destination.label))
    fun shows(matcher: SemanticsMatcher) = onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    when {
        !shows(isPlace and named) -> {
            onNode(more()).performClick()
            onNode(named and hasAnyAncestor(isPopup())).performClick()
        }
        shows(isPlace and named and hasAnyAncestor(hasScrollAction())) -> place(destination).performScrollTo().performClick()
        else -> place(destination).performClick()
    }
}

private fun text(id: Int): String = ApplicationProvider.getApplicationContext<CampusLifeApplication>().getString(id)
