package campuslife.android.ui

import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.test.junit4.ComposeTestRule

/**
 * What a keyboard does to the field in focus in [view], in one frame. The test library's own typing composes nothing, and
 * a keyboard marks the word it is at: a syllable as it grows, or a word already there that was tapped.
 */
internal fun ComposeTestRule.ime(view: View, act: InputConnection.() -> Unit) {
    runOnIdle { checkNotNull(view.onCreateInputConnection(EditorInfo())) { "no field has the keyboard" }.act() }
    waitForIdle()
}
