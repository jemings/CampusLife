package campuslife.android.search

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.R
import campuslife.android.ui.SEARCH_FIELD
import campuslife.android.ui.SEARCH_RESULTS
import kotlin.concurrent.thread
import org.robolectric.RuntimeEnvironment

/** What the user does with the search on the screen of [app]. */
internal class SearchRig(private val compose: ComposeTestRule, private val app: CampusLifeApplication) {
    val field = hasTestTag(SEARCH_FIELD)

    fun searchButton() = compose.onNode(hasContentDescription(app.getString(R.string.search)))

    fun search(words: String) {
        searchButton().performClick()
        type(words)
    }

    fun type(words: String) {
        compose.onNode(field).performTextInput(words)
    }

    fun result(text: String) = hasText(text, substring = true) and hasAnyAncestor(hasTestTag(SEARCH_RESULTS)) and hasClickAction()

    fun press(text: String) = press(result(text))

    fun press(button: SemanticsMatcher) {
        waitFor(button)
        compose.onNode(button).performClick()
        compose.waitForIdle()
    }

    fun scrollTo(text: String) {
        compose.onNode(hasTestTag(SEARCH_RESULTS)).performScrollToNode(hasText(text))
        compose.waitForIdle()
    }

    /** Which of [names] are on the screen among the results. */
    fun shown(names: List<String>): List<String> = names.filter { compose.onAllNodes(result(it)).fetchSemanticsNodes().isNotEmpty() }

    /** How far the results are scrolled, 0 at their top: it grows with the first row that shows, and how much of that is above. */
    fun place(): Int = compose.onNode(hasTestTag(SEARCH_RESULTS)).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value().toInt()

    fun back(scenario: ActivityScenario<MainActivity>) {
        compose.waitForIdle()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    /** The window folds or unfolds to [window], or turns, and the activity is made again. */
    fun becomes(scenario: ActivityScenario<MainActivity>, window: String) {
        RuntimeEnvironment.setQualifiers(window)
        scenario.recreate()
        compose.waitForIdle()
    }

    fun waitFor(matcher: SemanticsMatcher) = until { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    fun until(holds: () -> Boolean) = compose.waitUntil(10_000, holds)

    fun launched(work: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use(work)

    companion object {
        const val FOLDED = "w411dp-h960dp"
        const val UNFOLDED = "w750dp-h832dp"
        const val TURNED = "w832dp-h750dp-land"
    }
}

/** Room refuses the main thread. */
internal fun offMain(work: () -> Unit) {
    var failure: Throwable? = null
    thread { failure = runCatching(work).exceptionOrNull() }.join()
    failure?.let { throw it }
}
