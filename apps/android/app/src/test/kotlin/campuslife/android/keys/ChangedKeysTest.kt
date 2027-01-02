package campuslife.android.keys

import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.requestFocus
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.data.EntityRef
import campuslife.android.goTo
import campuslife.android.ui.RENAME_FIELD
import campuslife.android.ui.RENAME_SAVE
import campuslife.android.ui.SEARCH_FIELD
import campuslife.wire.MutableEntity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * A change of the user's holds wherever keys are heard or told of, and while that shows (#310 decision 13): for each act that can be
 * changed, a key of every kind there is to choose, none, and one that was another act's.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = UNFOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
class ChangedKeysTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val keys = ChangedKeys()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(keys).around(compose)

    private val rig by lazy { KeysRig(compose) }
    private val graph get() = rig.graph

    private val changeable = Act.entries.filter { !it.isFixed }

    private fun kinds(act: Act): List<List<KeyChord>> = listOf(
        listOf(KeyChord(KeyEvent.KEYCODE_J, ctrl = true)),
        listOf(KeyChord(KeyEvent.KEYCODE_J, ctrl = true, shift = true)),
        listOf(KeyChord(KeyEvent.KEYCODE_PAGE_UP), KeyChord(KeyEvent.KEYCODE_PAGE_DOWN)),
        listOf(KeyChord(KeyEvent.KEYCODE_PAGE_UP, ctrl = true), KeyChord(KeyEvent.KEYCODE_PAGE_DOWN, ctrl = true)),
        emptyList(),
        takenFrom(act).defaults.take(2),
    )

    /** The next act round the table: only a card's may be given a key that is a letter alone. */
    private fun takenFrom(act: Act): Act = (changeable.drop(act.ordinal + 1) + changeable).first { it.defaults.first().ctrl || act.name.startsWith("CARD_") }

    /** Every act's keys with [act] changed [to] these, worked out here and not by the table. */
    private fun expected(act: Act, to: List<KeyChord>): Map<Act, List<KeyChord>> = Act.entries.associateWith { if (it == act) to else it.defaults - to.toSet() }

    private val KeyChord.meta get() = (if (ctrl) CTRL else 0) or (if (shift) SHIFT else 0)

    private fun toldToSystem(): Map<String, List<Pair<Int, Int>>> {
        val groups = mutableListOf<KeyboardShortcutGroup>()
        compose.runOnIdle { compose.activity.onProvideKeyboardShortcuts(groups, null, 0) }
        return groups.flatMap { it.items }.groupBy({ "${it.label}" }, { it.keycode to it.modifiers })
    }

    /** The rows that show in the settings: the name of an act, and its keys. */
    private fun shown(): Map<String, String> = compose.onAllNodes(SemanticsMatcher("two texts") { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.size == 2 })
        .fetchSemanticsNodes().associate { row -> row.config[SemanticsProperties.Text].let { (act, keys) -> act.text to keys.text } }

    @Test
    fun `a changed key does its act in the window and both lists show it, and the key before does nothing`() {
        compose.goTo(Destination.SETTINGS)
        rig.on(rig.button(R.string.keyboard_shortcuts_show)).performScrollTo().performClick()
        // So that the focus goes to no button, whose own Space is.
        compose.runOnUiThread { compose.activity.touchMode(true) }
        val done = mutableListOf<Act>()
        compose.runOnIdle { for (act in changeable) compose.activity.doers.begin(act) { done += act } }
        fun does(key: KeyChord): List<Act> {
            done.clear()
            compose.runOnIdle { compose.activity.press(key.code, key.meta) }
            return done.toList()
        }

        for (act in changeable) for (to in kinds(act)) {
            val case = "$act to ${to.map { it.name }}"
            rig.does { keys.changes.value = mapOf(act to to) }

            val table = expected(act, to)
            assertEquals(case, table.filterValues { it.isNotEmpty() }.entries.associate { (each, its) -> rig.app.getString(each.label) to its.joinToString { it.name } }, shown())
            assertEquals(
                case,
                table.filterValues { it.isNotEmpty() }.entries.associate { (each, its) ->
                    rig.app.getString(each.label) to its.map { it.code to ((if (it.ctrl) KeyEvent.META_CTRL_ON else 0) or (if (it.shift) KeyEvent.META_SHIFT_ON else 0)) }
                },
                toldToSystem(),
            )
            for (key in to) assertEquals("$case, ${key.name}", listOf(act), does(key))
            for (key in act.defaults - to.toSet()) assertEquals("$case, ${key.name} before", emptyList<Act>(), does(key))
        }
    }

    private val field = hasTestTag(RENAME_FIELD) and hasAnyAncestor(isDialog())
    private var named = 0

    private fun title(): String {
        var found = ""
        kotlin.concurrent.thread { found = graph.db.cache().rowsOf("item").single().data }.join()
        return found
    }

    private fun ask() {
        rig.does { graph.renaming.ask(EntityRef(MutableEntity.ITEM, HubRows.id(1))) }
        rig.on(field).assertIsFocused()
    }

    /** Presses [key] in the dialog of a name with another name typed, in its field or on a button: that one [isStored], or is not. */
    private fun rename(key: KeyChord, inField: Boolean, isStored: Boolean) {
        val case = "${key.name} ${if (inField) "in the field" else "on a button"}"
        val name = "이름 ${++named}."
        ask()
        compose.onNode(field).performTextReplacement(name)
        if (!inField) {
            compose.runOnUiThread { ShadowDialog.getLatestDialog().window!!.decorView.touchMode(false) }
            rig.on(hasTestTag(RENAME_SAVE)).requestFocus().assertIsFocused()
        }
        compose.runOnIdle { ShadowDialog.getLatestDialog().press(key.code, key.meta) }
        if (isStored) {
            runCatching { rig.until { graph.renaming.asked.value == null } }.onFailure { throw AssertionError("$case stores nothing", it) }
        } else {
            // What is asked comes after what is being stored.
            rig.does { graph.renaming.close() }
            ask()
            rig.does { graph.renaming.close() }
        }
        assertEquals(case, isStored, name in title())
    }

    @Test
    fun `a changed key saves in the dialog, and the key before does nothing`() {
        rig.put(HubRows.task(1, "트리 과제"))

        for (to in kinds(Act.SAVE)) {
            rig.does { keys.changes.value = mapOf(Act.SAVE to to) }
            for (key in to) {
                rename(key, inField = false, isStored = true)
                // In a field a page key alone is the field's, as in the window.
                rename(key, inField = true, isStored = key.ctrl)
            }
            for (key in Act.SAVE.defaults - to.toSet()) rename(key, inField = true, isStored = false)
        }
    }

    /** All the letters but those that are the field's own, which the user is not to choose (decision 13). */
    private val letters = (KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) - "CVXZYAH".map { KeyEvent.KEYCODE_A + (it - 'A') }.toSet()

    @Test
    fun `each letter with Ctrl, and with Shift too, does an act while typing, in the window and in the dialog`() {
        rig.put(HubRows.task(1, "트리 과제"))
        rig.press(KeyEvent.KEYCODE_F, CTRL)
        rig.on(hasTestTag(SEARCH_FIELD)).assertIsFocused()
        var saved = 0
        compose.runOnIdle { compose.activity.doers.begin(Act.SAVE) { saved++ } }
        val chords = letters.flatMap { code -> listOf(false, true).map { KeyChord(code, ctrl = true, shift = it) } }

        for ((at, key) in chords.withIndex()) {
            rig.does { keys.changes.value = mapOf(Act.SAVE to listOf(key)) }
            compose.runOnIdle { compose.activity.press(key.code, key.meta) }
            assertEquals("${key.name} in the window", at + 1, saved)
        }
        for (key in chords) {
            rig.does { keys.changes.value = mapOf(Act.SAVE to listOf(key)) }
            rename(key, inField = true, isStored = true)
        }
    }
}
