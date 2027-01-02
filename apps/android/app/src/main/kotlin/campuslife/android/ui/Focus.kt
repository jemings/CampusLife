package campuslife.android.ui

import android.content.res.Configuration
import androidx.compose.foundation.onFocusedBoundsChanged
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import campuslife.android.keys.LocalDoers

/** Whether a hardware keyboard is there to type on. All that asks for the focus unasked does so only then: it would bring the soft keyboard. */
@Composable
internal fun hasKeyboard(): Boolean = LocalConfiguration.current.let {
    // One that is there and covered is none: the soft keyboard comes as without it.
    it.keyboard == Configuration.KEYBOARD_QWERTY && it.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES
}

/** The focus within the shell (#310 decisions 5 and 6): where it goes when nothing has it, and what the outline is around. */
internal class ShellFocus {
    /** What shows of the destination, below the ways to the others. */
    val content = FocusRequester()

    var isHeld by mutableStateOf(false)

    /** What takes the focus itself: a button, a row. */
    var child: LayoutCoordinates? by mutableStateOf(null, neverEqualPolicy())

    /** A [focusArea], which Compose tells nobody of. */
    var area: LayoutCoordinates? by mutableStateOf(null, neverEqualPolicy())

    /** Where the focus is within [root]; null where there is nothing of it to see. */
    fun within(root: LayoutCoordinates): Rect? {
        val at = (child ?: area)?.takeIf { it.isAttached && root.isAttached } ?: return null
        return root.localBoundingBoxOf(at).takeUnless { it.isEmpty }
    }
}

internal val LocalShellFocus = staticCompositionLocalOf { ShellFocus() }

/**
 * A part of the screen that takes the focus as a whole, by [requester] and with a keyboard there: its keys are then no button's,
 * and Tab goes on to what is in it.
 */
@Composable
internal fun Modifier.focusArea(requester: FocusRequester): Modifier {
    val shell = LocalShellFocus.current
    val typed = hasKeyboard()
    val here = remember { Here() }
    DisposableEffect(shell) { onDispose { if (here.isFocused) shell.area = null } }
    return focusProperties { canFocus = typed }
        .focusRequester(requester)
        .onFocusChanged {
            if (it.isFocused != here.isFocused) shell.area = if (it.isFocused) here.at else null
            here.isFocused = it.isFocused
        }
        .onGloballyPositioned {
            here.at = it
            if (here.isFocused) shell.area = it
        }
        .focusTarget()
}

private class Here {
    var at: LayoutCoordinates? = null
    var isFocused = false
}

/** The first field of a form takes the focus as the user opens it, once: a fold does not bring it back from elsewhere. */
@Composable
internal fun Modifier.firstFocus(): Modifier {
    val field = remember { FocusRequester() }
    var asked by rememberSaveable { mutableStateOf(false) }
    val typed = hasKeyboard()
    LaunchedEffect(Unit) {
        if (!asked && typed) field.requestFocus()
        asked = true
    }
    return focusRequester(field)
}

/**
 * What had the focus as it was turned off, not [enabled], takes it again once it is on, where the user gave it to neither another
 * field nor a button meanwhile.
 */
@Composable
internal fun Modifier.keepsFocus(enabled: Boolean): Modifier {
    val field = remember { FocusRequester() }
    val turned = remember { Turned() }
    val isOn by rememberUpdatedState(enabled)
    val typed = hasKeyboard()
    val shell = LocalShellFocus.current
    val doers = LocalDoers.current
    LaunchedEffect(enabled) {
        if (!enabled) {
            turned.fellTo = shell.child
        } else if (turned.isOwed) {
            turned.isOwed = false
            val isUntouched = !doers.typing && (shell.child == null || shell.child === turned.fellTo)
            if (typed && isUntouched) field.requestFocus()
        }
    }
    return focusRequester(field).onFocusChanged {
        if (turned.hadFocus && !it.isFocused && !isOn) turned.isOwed = true
        turned.hadFocus = it.isFocused
    }
}

private class Turned {
    var hadFocus = false

    /** It lost the focus only as it was turned off. */
    var isOwed = false

    /** What the window gave the focus to in its place, if it did. */
    var fellTo: LayoutCoordinates? = null
}

/**
 * Keeps the focus within the shell while there is a keyboard: the destination has it at first, where the window would give it to
 * the button that stands first, and again as what had it leaves the screen.
 */
@Composable
internal fun KeepsFocus(shell: ShellFocus) {
    val typed = hasKeyboard()
    val doers = LocalDoers.current
    var begun by remember { mutableStateOf(false) }
    LaunchedEffect(typed, shell.isHeld) {
        if (!typed || (begun && shell.isHeld)) return@LaunchedEffect
        // What comes in its place may take it first.
        withFrameNanos {}
        if (if (begun) !shell.isHeld else !doers.typing) shell.content.requestFocus()
        begun = true
    }
}

private val OUTLINE: Dp = 3.dp
private val HALO: Dp = 2.dp
private val OUTLINE_CORNER: Dp = 8.dp

/**
 * The one outline of what has the focus, over the whole shell. It is dark on light whatever it lies on, as it brings its own
 * ground: Material's own sign is a tint of about 1.2:1 (WCAG 1.4.11 asks for 3:1). None shows after a touch, nor in a text field,
 * which shows its own.
 */
@Composable
internal fun Modifier.outlinesFocus(shell: ShellFocus): Modifier {
    val isShown = LocalInputModeManager.current.inputMode == InputMode.Keyboard && !LocalDoers.current.typing
    val line = MaterialTheme.colorScheme.onSurface
    val ground = MaterialTheme.colorScheme.surface
    val bounds = remember(shell) { { at: LayoutCoordinates? -> shell.child = at } }
    val root = remember { Here() }
    return onFocusChanged { shell.isHeld = it.hasFocus }
        .onGloballyPositioned { root.at = it }
        .drawWithContent {
            drawContent()
            if (isShown) root.at?.let(shell::within)?.let { outline(it, line, ground) }
        }
        .onFocusedBoundsChanged(bounds)
}

/** Within what is drawn: what has the focus may reach its edge. */
private fun DrawScope.outline(around: Rect, line: Color, ground: Color) {
    val half = (OUTLINE / 2 + HALO).toPx()
    val at = around.inflate(half).intersect(Rect(half, half, size.width - half, size.height - half))
    if (at.isEmpty) return
    val corner = CornerRadius(OUTLINE_CORNER.toPx())
    drawRoundRect(ground, at.topLeft, at.size, corner, Stroke((OUTLINE + HALO * 2).toPx()))
    drawRoundRect(line, at.topLeft, at.size, corner, Stroke(OUTLINE.toPx()))
}
