package campuslife.android.keys

import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.withKeyDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.data.EntityRef
import campuslife.android.goTo
import campuslife.android.ui.CREATE_SCREEN
import campuslife.android.ui.CREATE_TITLE
import campuslife.android.ui.CampusModel.Editing
import campuslife.android.ui.ITEM_DUE_DATE
import campuslife.android.ui.ITEM_DUE_TIME
import campuslife.android.ui.ITEM_REMINDER_DATE
import campuslife.android.ui.ITEM_REMINDER_TIME
import campuslife.android.ui.QUICK_NOTE_TEXT
import campuslife.android.ui.RENAME_FIELD
import campuslife.android.ui.TermDraft
import campuslife.wire.MutableEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What is typed in a form, by the keys alone (#310): its first field, Ctrl+S, and an Esc that loses none of it. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = FOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
open class FormKeysTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    internal val rig = KeysRig(compose)
    internal val graph get() = rig.graph

    private fun save() = assertTrue(rig.press(KeyEvent.KEYCODE_S, CTRL))

    private fun esc() = assertTrue(rig.press(KeyEvent.KEYCODE_ESCAPE))

    @Test
    fun `a new item takes the first field at once, keeps what was typed past two Esc, and is stored with Ctrl+S`() {
        val title = hasTestTag(CREATE_TITLE)
        compose.goTo(Destination.AGENDA)
        rig.does { graph.agenda.creator.start() }
        rig.on(title).assertIsFocused()
        rig.type(title, "트리 과제")

        esc()
        rig.on(title).assertIsNotFocused().assertTextContains("트리 과제")
        esc()
        compose.onNode(hasTestTag(CREATE_SCREEN)).assertDoesNotExist()
        rig.does { graph.agenda.creator.start() }
        rig.on(title).assertTextContains("트리 과제")

        save()

        rig.until { graph.agenda.creator.form.value == null }
        rig.until { rows("item").any { "트리 과제" in it } }
    }

    internal fun rows(entity: String): List<String> {
        var found = emptyList<String>()
        kotlin.concurrent.thread { found = graph.db.cache().rowsOf(entity).map { it.data } }.join()
        return found
    }

    @Test
    fun `a note of home is stored with Ctrl+S, from outside its field too, and waits past Esc`() {
        val note = hasTestTag(QUICK_NOTE_TEXT)
        rig.does { graph.quickNote.open() }
        rig.type(note, "내일 준비물")
        esc()
        esc()
        compose.onNode(note).assertDoesNotExist()
        rig.does { graph.quickNote.open() }
        rig.on(note).assertTextContains("내일 준비물")

        esc()
        save()

        rig.until { rows("capture").any { "내일 준비물" in it } }
    }

    @Test
    fun `Ctrl+S on a note with nothing in it stores nothing`() {
        rig.does { graph.quickNote.open() }
        rig.on(hasTestTag(QUICK_NOTE_TEXT)).assertIsFocused()

        rig.press(KeyEvent.KEYCODE_S, CTRL)

        assertEquals(emptyList<String>(), rows("capture"))
        assertTrue(graph.quickNote.state.value.open)
    }

    @Test
    fun `a term takes its first field and is stored with Ctrl+S, and the lead of the alarm beside it with the same key there`() {
        compose.goTo(Destination.CAMPUS)
        val lead = hasText(rig.app.getString(R.string.alarm_lead_minutes)) and hasSetTextAction()
        rig.on(lead).requestFocus()
        rig.on(lead).performTextReplacement("25")
        save()
        rig.until { graph.campus.classAlarms().leadMinutes == 25 }

        rig.does { graph.campus.edit(Editing.Term(null, TermDraft(year = "2027", startsOn = "2027-03-02", endsOn = "2027-06-20"))) }
        val title = hasText(rig.app.getString(R.string.campus_title)) and hasSetTextAction()
        rig.on(title).assertIsFocused()
        rig.type(title, "1학기")
        esc()
        assertNotNull(graph.campus.forms.value.shown)

        save()

        rig.until { rows("item").any { "1학기" in it } }
    }

    @Test
    fun `a due time and a reminder typed on an item are stored with Ctrl+S, each where it is typed`() {
        rig.put(HubRows.task(1, "트리 과제"))
        compose.runOnUiThread { compose.activity.openItem(HubRows.id(1)) }
        rig.on(rig.button(R.string.item_due_move)).performScrollTo().performClick()
        rig.on(hasTestTag(ITEM_DUE_DATE)).assertIsFocused()
        rig.type(hasTestTag(ITEM_DUE_DATE), "2099-03-05")
        rig.type(hasTestTag(ITEM_DUE_TIME), "18:00")
        save()
        rig.until { rows("item").single().contains("2099-03-05") }

        rig.type(hasTestTag(ITEM_REMINDER_DATE), "2099-03-04")
        rig.type(hasTestTag(ITEM_REMINDER_TIME), "09:00")
        save()
        rig.until { rows("item").single().contains("2099-03-04") }
    }

    @Test
    @Config(qualifiers = "+keyshidden-nokeys")
    fun `without a keyboard no form takes the focus as it opens`() {
        compose.goTo(Destination.AGENDA)
        rig.does { graph.agenda.creator.start() }
        rig.on(hasTestTag(CREATE_TITLE)).assertIsNotFocused()
        compose.goTo(Destination.CAMPUS)
        rig.does { graph.campus.edit(Editing.Term(null, TermDraft())) }

        compose.waitForIdle()

        compose.onNode(isFocused() and hasSetTextAction()).assertDoesNotExist()
    }
}

@Config(qualifiers = UNFOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
class FormKeysUnfoldedTest : FormKeysTest() {
    @Test
    fun `a new name is stored with Ctrl+S in its dialog`() {
        rig.put(HubRows.task(1, "트리 과제"))
        rig.does { graph.renaming.ask(EntityRef(MutableEntity.ITEM, HubRows.id(1))) }
        val field = hasTestTag(RENAME_FIELD) and hasAnyAncestor(isDialog())
        rig.on(field).assertIsFocused()
        rig.type(field, " 둘째")

                compose.onNode(field).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.S) } }

        rig.until { rows("item").any { "트리 과제 둘째" in it } }
        rig.until { graph.renaming.asked.value == null }
    }
}
