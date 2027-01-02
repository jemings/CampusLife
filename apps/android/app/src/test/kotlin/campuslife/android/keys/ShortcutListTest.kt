package campuslife.android.keys

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.goTo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Where the app tells of its keys: the list of the system and the settings (#310 decisions 7 and 13). One key is changed, as its user will. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = FOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
class ShortcutListTest {
    private val compose = createAndroidComposeRule<MainActivity>()

    /** Before the activity, which has the keys of the graph there is. */
    private val changed = object : ExternalResource() {
        override fun before() {
            val graph = (RuntimeEnvironment.getApplication() as CampusLifeApplication).graph
            ReflectionHelpers.setField(graph, "shortcuts\$delegate", lazyOf(Shortcuts(MutableStateFlow(mapOf(Act.SEARCH to listOf(KeyChord(KeyEvent.KEYCODE_J, ctrl = true)))))))
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(changed).around(compose)

    private val rig by lazy { KeysRig(compose) }
    private val app get() = rig.app

    private fun listed(): Map<String, List<Pair<Int, Int>>> {
        val groups = mutableListOf<KeyboardShortcutGroup>()
        compose.runOnIdle { compose.activity.onProvideKeyboardShortcuts(groups, null, 0) }
        return groups.flatMap { it.items }.groupBy({ "${it.label}" }, { it.keycode to it.modifiers })
    }

    @Test
    fun `the system's list has each act with the keys that do it now`() {
        val listed = listed()

        assertEquals(Act.entries.map { app.getString(it.label) }.toSet(), listed.keys)
        assertEquals(listOf(KeyEvent.KEYCODE_J to KeyEvent.META_CTRL_ON), listed[app.getString(Act.SEARCH.label)])
        assertEquals(listOf(KeyEvent.KEYCODE_ESCAPE to 0), listed[app.getString(Act.BACK.label)])
        assertEquals(3, listed.getValue(app.getString(Act.PAGE_NEXT.label)).size)
        assertFalse(rig.press(KeyEvent.KEYCODE_F, CTRL))
        for ((code, held) in listed.getValue(app.getString(Act.SEARCH.label))) assertTrue(rig.press(code, held))
        assertTrue(rig.graph.search.searching.value)
    }

    @Test
    fun `the settings list each act with its keys once asked`() {
        compose.goTo(Destination.SETTINGS)
        compose.onNode(hasText("Ctrl+J")).assertDoesNotExist()

        rig.on(rig.button(R.string.keyboard_shortcuts_show)).performScrollTo().performClick()

        for (keys in listOf("Ctrl+J", "Ctrl+S", "Ctrl+[, Ctrl+PageUp, PageUp", "Space", "Esc")) rig.on(hasText(keys)).assertExists()
        compose.onNode(hasText("Ctrl+F")).assertDoesNotExist()
        for (act in listOf(Act.SAVE, Act.CARD_REVEAL, Act.ZOOM_RESET)) rig.on(hasText(app.getString(act.label))).assertExists()
    }

    private fun openHardKeyboard() {
        compose.goTo(Destination.SETTINGS)
        rig.on(rig.button(R.string.keyboard_language_open)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test
    fun `the phone's settings of a hardware keyboard open`() {
        openHardKeyboard()

        assertEquals(Settings.ACTION_HARD_KEYBOARD_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        compose.onNode(hasText(app.getString(R.string.keyboard_language_path))).assertDoesNotExist()
    }

    @Test
    fun `on a phone without that screen its settings open, and the way there is told`() {
        shadowOf(app).checkActivities(true)
        val settings = ComponentName("com.android.settings", "com.android.settings.Settings")
        shadowOf(app.packageManager).addActivityIfNotPresent(settings)
        shadowOf(app.packageManager).addIntentFilterForActivity(settings, IntentFilter(Settings.ACTION_SETTINGS).apply { addCategory(Intent.CATEGORY_DEFAULT) })
        openHardKeyboard()

        assertEquals(Settings.ACTION_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        rig.on(hasText(app.getString(R.string.keyboard_language_path))).assertExists()
    }

    @Test
    fun `on a phone without either the way there is told all the same`() {
        shadowOf(app).checkActivities(true)
        openHardKeyboard()

        assertNull(shadowOf(compose.activity).nextStartedActivity)
        rig.on(hasText(app.getString(R.string.keyboard_language_path))).assertExists()
    }
}
