package campuslife.android.ui

import android.content.Context
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.keys.Act
import campuslife.android.keys.LocalDoers
import campuslife.android.keys.doers
import campuslife.android.keys.press
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TextViewTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private fun text(id: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private fun file(content: String): File = folder.newFile().apply { writeText(content) }

    private fun waitFor(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun `the keys that turn pages move a text by a screenful, and no further than its ends`() {
        val long = file((0 until 50).joinToString("\n") { "$it 번째 " + "가".repeat(900) })
        val pieces = mutableListOf<Int>()
        val doers = doers()
        compose.setContent {
            CompositionLocalProvider(LocalDoers provides doers) { TextView(long, at = 0, pieces::add, onLost = {}, onSave = null, Modifier.height(300.dp)) }
        }
        compose.waitUntil(10_000) { pieces.isNotEmpty() }
        fun press(act: Act) {
            compose.runOnIdle { assertTrue(doers.press(act)) }
            compose.waitForIdle()
        }

        press(Act.PAGE_NEXT)
        val down = pieces.last()
        assertTrue("$down", down > 0)
        compose.onNodeWithTag(TEXT_TAG).onChildren().onFirst().assertTextContains("$down 번째", substring = true)
        repeat(2) { press(Act.PAGE_PREVIOUS) }
        assertEquals(0, pieces.last())
    }

    @Test
    fun `a text opens where the reader was, and tells where the reader goes`() {
        val pieces = mutableListOf<Int>()
        val long = file((0 until 50).joinToString("\n") { "$it 번째 " + "가".repeat(900) })
        compose.setContent { TextView(long, at = 20, pieces::add, onLost = {}, onSave = null, Modifier.height(300.dp)) }

        waitFor("20 번째")
        compose.onNodeWithTag(TEXT_TAG).performScrollToIndex(40)
        compose.waitForIdle()

        assertEquals(20 to 40, pieces.first() to pieces.last())
    }

    @Test
    fun `of a text too long the beginning is read, and the screen says so and offers the whole`() {
        val read = readTextOf(file("가나다라"), most = 7) as ReadText.Shown
        assertEquals(listOf("가나") to true, read.pieces to read.cut)
        assertFalse((readTextOf(file("가나다라")) as ReadText.Shown).cut)

        var saves = 0
        val huge = folder.newFile().apply { writeText("줄\n".repeat(600_000)) }
        compose.setContent { TextView(huge, at = 0, {}, onLost = {}, onSave = { saves++ }) }
        waitFor(text(R.string.text_cut))
        compose.onNodeWithText(text(R.string.materials_save)).performClick()
        assertEquals(1, saves)
    }

    @Test
    fun `an empty text says that it is, and one that is gone is asked for again`() {
        var lost = 0
        compose.setContent {
            TextView(file(""), at = 0, {}, onLost = {}, onSave = null, Modifier.height(100.dp))
            TextView(File(folder.root, "gone"), at = 0, {}, onLost = { lost++ }, onSave = null)
        }

        waitFor(text(R.string.text_empty))
        compose.onNodeWithText(text(R.string.text_empty)).assertIsDisplayed()
        compose.waitUntil(10_000) { lost > 0 }
        assertTrue(readTextOf(File(folder.root, "gone")) == ReadText.Gone)
    }
}
