package campuslife.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.android.R
import campuslife.android.ui.HomeFixtures.board
import campuslife.android.ui.HomeFixtures.course
import campuslife.android.ui.HomeFixtures.slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** Home's one column at any height it may be left, whatever took the rest (#15 decision 18). */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeHeightsTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val shown = HomeShown(board("2026-03-04T08:00", course("자료구조", slot(listOf(3), "09:00", "10:15"))), microphoneRefused = true)
    private var height by mutableStateOf(0)
    private var type by mutableStateOf(1f)

    @Test
    fun `at every height the list is reached, and start recording stays below it when there is room for both`() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, type)) {
                Box(Modifier.size(320.dp, height.dp).testTag(ROOM)) {
                    HomeContent(AppLayout(NavigationSuiteType.ShortNavigationBarCompact), shown, HomeActions({}, {}, {}, {}, {}, {}))
                }
            }
        }
        for (scale in listOf(1f, 2f)) {
            var pinned = false
            for (dp in 60..460 step 20) {
                type = scale
                height = dp
                compose.waitForIdle()
                for (text in listOf(R.string.home_note, R.string.home_awaiting)) reach(hasText(app.getString(text)))
                compose.onNodeWithTag(HOME_LIST).performScrollToIndex(0)
                val sight = compose.onAllNodes(hasTestTag(HOME_RECORD)).fetchSemanticsNodes().singleOrNull()
                val room = compose.onNodeWithTag(ROOM).fetchSemanticsNode().boundsInRoot
                val below = sight != null && sight.boundsInRoot.bottom > room.bottom - 16f && sight.size.height == sight.boundsInRoot.height.toInt()
                assertTrue("at $dp and $scale it scrolls away again", below || !pinned)
                pinned = below
                if (!below) reach(hasTestTag(HOME_RECORD))
                compose.onNodeWithTag(HOME_RECORD).assertIsDisplayed()
                compose.onAllNodes(hasTestTag(HOME_RECORD)).assertCountEquals(1)
            }
            assertEquals("at $height and $scale", true, pinned)
        }
    }

    /** Asked of its height first, as the test library scrolls a list by its height and so never ends in one of none. */
    private fun reach(matcher: SemanticsMatcher) {
        assertTrue("at $height and $type the list has no room", compose.onNodeWithTag(HOME_LIST).fetchSemanticsNode().size.height > 0)
        compose.onNodeWithTag(HOME_LIST).performScrollToNode(matcher)
        compose.onNode(matcher).performScrollTo().assertIsDisplayed()
    }

    private companion object {
        const val ROOM = "room"
    }
}
