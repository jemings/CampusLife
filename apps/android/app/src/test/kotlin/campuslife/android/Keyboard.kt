package campuslife.android

import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario

/**
 * The soft keyboard over the lowest [height] pixels of the window, as the system tells a window. One that floats is
 * [visible] and covers nothing.
 */
internal fun ActivityScenario<MainActivity>.keyboard(height: Int, visible: Boolean = height > 0) {
    val ime = WindowInsetsCompat.Type.ime()
    val insets = WindowInsetsCompat.Builder().setInsets(ime, Insets.of(0, 0, 0, height)).setVisible(ime, visible).build()
    onActivity { ViewCompat.dispatchApplyWindowInsets(it.window.decorView, insets) }
}
