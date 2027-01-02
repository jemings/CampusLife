package campuslife.android.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.KeyEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.keys.Act
import campuslife.android.keys.WITH_KEYBOARD
import campuslife.android.keys.doers
import campuslife.android.keys.press
import campuslife.android.keys.touchMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** What has the focus in the shell, and the outline around it (#310 decisions 5 and 6). */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = WITH_KEYBOARD)
class FocusTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val doers = doers()
    private var isThere by mutableStateOf(true)
    private var isStoring by mutableStateOf(false)
    private val button = hasText("단추")
    private val field = hasTestTag("field")
    private val other = hasTestTag("other")

    private fun show() {
        touch(false)
        compose.activity.setContent {
            AppWindow(doers) {
                AppShell(AppLayout.of(currentWindowAdaptiveInfo()), Destination.HOME, onGo = {}, awaiting = 0, status = emptyList()) {
                    Column(Modifier.padding(24.dp)) {
                        if (isThere) Button(onClick = {}) { Text("단추") }
                        DraftField("", {}, { Text("칸") }, Modifier.testTag("field"), enabled = !isStoring)
                        DraftField("", {}, { Text("다른 칸") }, Modifier.testTag("other"))
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun press(code: Int) {
        compose.runOnUiThread { compose.activity.press(code) }
        compose.waitForIdle()
    }

    /** The colours met in [window] on the way out of the left side of [around], half way down it. */
    private fun beside(around: SemanticsNodeInteraction, window: View = compose.activity.window.decorView): List<Color> {
        compose.waitForIdle()
        val at: Rect = around.fetchSemanticsNode().boundsInRoot
        val drawn = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { window.draw(android.graphics.Canvas(drawn)) }
        return (0..10).map { Color(drawn.getPixel(at.left.toInt() - 1 - it, at.center.y.toInt())) }
    }

    private fun contrast(one: Color, other: Color): Float = (maxOf(one.luminance(), other.luminance()) + 0.05f) / (minOf(one.luminance(), other.luminance()) + 0.05f)

    private fun touch(on: Boolean) {
        compose.runOnUiThread { compose.activity.touchMode(on) }
        compose.waitForIdle()
    }

    @Test
    fun `what has the focus is outlined at 3 to 1 or more, and after a touch nothing is`() {
        show()
        val plain = beside(compose.onNode(button)).last()
        compose.onNode(button).requestFocus()

        val drawn = beside(compose.onNode(button))
        assertTrue("$drawn", drawn.any { contrast(it, plain) >= 3f })

        touch(true)
        assertEquals(List(11) { plain }, beside(compose.onNode(button)))
    }

    @Test
    fun `a text field shows its own focus alone`() {
        show()
        val before = beside(compose.onNode(field))

        compose.onNode(field).requestFocus()

        compose.onNode(field).assertIsFocused()
        assertEquals(before, beside(compose.onNode(field)))
    }

    @Test
    fun `at first the destination has the focus, and Tab goes on to what is first in it`() {
        show()
        compose.onNode(isFocused()).assertDoesNotExist()

        press(KeyEvent.KEYCODE_TAB)

        compose.onNode(button).assertIsFocused()
    }

    @Test
    fun `the destination has the focus again as what had it leaves the screen`() {
        show()
        compose.onNode(button).requestFocus()

        isThere = false
        compose.waitForIdle()
        compose.onNode(isFocused()).assertDoesNotExist()
        press(KeyEvent.KEYCODE_TAB)

        compose.onNode(field).assertIsFocused()
    }

    @Test
    fun `Esc in a text field leaves it for the destination`() {
        show()
        compose.onNode(field).requestFocus()

        compose.runOnUiThread { doers.press(Act.BACK) }
        compose.waitForIdle()

        compose.onNode(field).assertIsNotFocused()
        assertEquals(false, doers.typing)
    }

    /** Has the field off while what is typed in it is stored, and [meanwhile] done. */
    private fun store(meanwhile: () -> Unit = {}) {
        isStoring = true
        compose.waitForIdle()
        assertEquals(false, doers.typing)
        meanwhile()
        isStoring = false
        compose.waitForIdle()
    }

    @Test
    fun `a field that was off while it was stored has the focus again, where nothing took it meanwhile`() {
        show()
        compose.onNode(field).requestFocus()
        store()
        compose.onNode(field).assertIsFocused()

        store { compose.onNode(button).requestFocus() }
        compose.onNode(button).assertIsFocused()
        store()
        compose.onNode(button).assertIsFocused()
    }

    @Test
    fun `what the user went to before it was stored, or another field since, keeps the focus`() {
        show()
        compose.onNode(field).requestFocus()
        compose.onNode(button).requestFocus()
        store()
        compose.onNode(button).assertIsFocused()

        compose.onNode(field).requestFocus()
        store { compose.onNode(other).requestFocus() }
        compose.onNode(other).assertIsFocused()
    }

    @Test
    fun `a dialog with keys of its own outlines its focus as the shell does`() {
        compose.activity.setContent {
            AppWindow(doers) {
                AppDialog(onDismissRequest = {}, title = { Text("묻기") }, confirmButton = { Button(onClick = {}) { Text("단추") } }, dismissButton = {}) { Text("글") }
            }
        }
        compose.waitForIdle()
        val dialog = { ShadowDialog.getLatestDialog().window!!.decorView }
        fun mode(touch: Boolean) = compose.runOnUiThread { dialog().touchMode(touch) }.also { compose.waitForIdle() }
        mode(touch = true)
        val plain = beside(compose.onNode(button), dialog())
        mode(touch = false)
        compose.onNode(button).requestFocus()

        val drawn = beside(compose.onNode(button), dialog())
        assertTrue("$drawn", drawn.any { contrast(it, plain.last()) >= 3f })

        mode(touch = true)
        assertEquals(plain, beside(compose.onNode(button), dialog()))
    }

    /** As of a phone whose keyboard slides under it: with it covered the system brings the soft one. */
    @Test
    fun `a keyboard that is there and covered is none, and open it is one`() {
        var covered by mutableStateOf(Configuration.HARDKEYBOARDHIDDEN_YES)
        var there: Boolean? = null
        compose.activity.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                keyboard = Configuration.KEYBOARD_QWERTY
                hardKeyboardHidden = covered
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) { there = hasKeyboard() }
        }
        compose.waitForIdle()
        assertEquals(false, there)

        covered = Configuration.HARDKEYBOARDHIDDEN_NO
        compose.waitForIdle()
        assertEquals(true, there)
    }

    @Test
    @Config(qualifiers = "+keyshidden-nokeys")
    fun `without a keyboard nothing asks for the focus`() {
        show()
        touch(true)

        compose.onNode(isFocused()).assertDoesNotExist()
        // Nor does a field that was off: it would bring the soft keyboard back.
        compose.onNode(field).requestFocus()
        store()
        compose.onNode(field).assertIsNotFocused()
        touch(false)
        press(KeyEvent.KEYCODE_TAB)
        // The first thing in the window, as ever.
        compose.onNode(button).assertIsNotFocused()
    }
}
