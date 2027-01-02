package campuslife.android.keys

import android.app.Activity
import android.app.Dialog
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import campuslife.android.CampusLifeApplication
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowKeyCharacterMap
import org.robolectric.util.ReflectionHelpers

/**
 * Presses [code] as a hardware keyboard does, with [meta] held, and lets go of it: whether the app took it. `performKeyInput` asks
 * Compose alone, and the Activity has a say too.
 */
internal fun Activity.press(code: Int, meta: Int = 0, repeat: Int = 0): Boolean = pressed(code, meta, repeat, ::dispatchKeyEvent)

/** The same in the window of a dialog, which has the keyboard while it shows. */
internal fun Dialog.press(code: Int, meta: Int = 0, repeat: Int = 0): Boolean = pressed(code, meta, repeat, ::dispatchKeyEvent)

private fun pressed(code: Int, meta: Int, repeat: Int, dispatch: (KeyEvent) -> Boolean): Boolean {
    val taken = (0..repeat).map { dispatch(KeyEvent(0, it.toLong(), KeyEvent.ACTION_DOWN, code, it, meta)) }
    dispatch(KeyEvent(0, repeat + 1L, KeyEvent.ACTION_UP, code, 0, meta))
    return taken.first()
}

/** The app with the keys [changes] gives its acts, as its user will change them: put in before the activity is there. */
internal class ChangedKeys(vararg first: Pair<Act, List<KeyChord>>) : ExternalResource() {
    val changes = MutableStateFlow(mapOf(*first))

    override fun before() {
        val graph = (RuntimeEnvironment.getApplication() as CampusLifeApplication).graph
        ReflectionHelpers.setField(graph, "shortcuts\$delegate", lazyOf(Shortcuts(changes)))
    }
}

/** What a screen alone in a test has in place of the window's. */
internal fun doers() = Doers(Shortcuts(MutableStateFlow(emptyMap())))

/** The first key of [act] on a screen alone in a test, with [repeat] more as it stays down: whether anything there did it. */
internal fun Doers.press(act: Act, repeat: Int = 0): Boolean {
    val key = shortcuts.table.value.keysOf(act).first()
    val taken = (0..repeat).map { KeyEvent(0, it.toLong(), KeyEvent.ACTION_DOWN, key.code, it, if (key.ctrl) CTRL else 0) }.map { hears(it) { false } }
    return taken.first()
}

/** Has the window show as after a touch, or as after a key that moves the focus: the system tells it so before either comes. */
internal fun Activity.touchMode(on: Boolean) = window.decorView.touchMode(on)

internal fun View.touchMode(on: Boolean) {
    val root = ReflectionHelpers.callInstanceMethod<Any>(this, "getViewRootImpl")
    ReflectionHelpers.callInstanceMethod<Boolean>(root, "ensureTouchMode", ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, on))
    check(isInTouchMode == on)
}

internal const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
internal const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
internal const val ALT = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
internal const val META = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON

/** A qualifier that adds a hardware keyboard that is there to what a window has. */
internal const val WITH_KEYBOARD = "+keysexposed-qwerty"

/** What a US keyboard writes, as the system has it. Robolectric's writes the letter of a key with Ctrl or Alt held too. */
@Implements(KeyCharacterMap::class)
internal class WritingKeys : ShadowKeyCharacterMap() {
    @Implementation
    fun get(code: Int, meta: Int): Int = when {
        meta and (KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_META_ON) != 0 -> 0
        code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> (if (meta and KeyEvent.META_SHIFT_ON != 0) 'A' else 'a').code + code - KeyEvent.KEYCODE_A
        code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> '0'.code + code - KeyEvent.KEYCODE_0
        code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 && meta and KeyEvent.META_NUM_LOCK_ON != 0 -> '0'.code + code - KeyEvent.KEYCODE_NUMPAD_0
        code == KeyEvent.KEYCODE_SPACE -> ' '.code
        else -> 0
    }
}
internal const val FOLDED_WITH_KEYBOARD = "w411dp-h960dp-keysexposed-qwerty"
internal const val UNFOLDED_WITH_KEYBOARD = "w832dp-h750dp-land-keysexposed-qwerty"
