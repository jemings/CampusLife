package campuslife.android.keys

import android.view.KeyEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.requestFocus
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.goTo
import campuslife.android.ui.CARDS_ROUND
import campuslife.wire.CreateRecall
import campuslife.wire.MutationSerializer
import campuslife.wire.Rating
import campuslife.wire.wireJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** A review done with the keys alone (#310 decisions 3 and 5), folded: what begins it is gone by then, and unfolded it is not. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = FOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
open class CardKeysTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val rig = KeysRig(compose)
    private val app = rig.app
    private val cards get() = app.graph.cards
    private val round get() = cards.state.value.round

    private fun press(code: Int, meta: Int = 0, repeat: Int = 0): Boolean = rig.press(code, meta, repeat)

    private fun until(holds: () -> Boolean) = rig.until(holds)

    private fun begin(cards: Int = 3) {
        rig.put(*Array(cards) { HubRows.flashcard(it + 1, "앞면 ${it + 1}", explanation = "뒷면 ${it + 1}") })
        rig.untouched()
        compose.goTo(Destination.CARDS)
        until { this.cards.deck.value?.due?.size == cards }
        val start = compose.onNode(hasText(app.getString(R.string.cards_start, cards)) and hasClickAction())
        start.performScrollTo().requestFocus()
        press(KeyEvent.KEYCODE_ENTER)
        until { round?.card != null }
    }

    private fun rated(): Int = round!!.rated

    @Test
    fun `Space shows the answer, and 1 to 4 rate the card, on the number pad too`() {
        begin(cards = 4)
        val keys = listOf(KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_2, KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_4)
        for ((at, key) in keys.withIndex()) {
            assertFalse("nothing is rated unseen", press(KeyEvent.KEYCODE_3))
            assertTrue(press(KeyEvent.KEYCODE_SPACE))
            assertTrue(round!!.revealed)
            press(KeyEvent.KEYCODE_SPACE)
            assertTrue("Space asks for no more", round!!.revealed)

            assertTrue(press(key))
            until { rated() == at + 1 }
        }

        val recorded = runBlocking(Dispatchers.IO) { app.graph.db.outbox().all() }.filter { it.entity == "recall" }
            .map { (wireJson.decodeFromString(MutationSerializer, it.body) as CreateRecall).data.rating }
        assertEquals(Rating.entries, recorded)
    }

    /** The second answer comes up under a key that is still down; what stores the first alone hides no more than that one. */
    @Test
    fun `a key held down rates one card`() {
        begin()
        press(KeyEvent.KEYCODE_SPACE)

        press(KeyEvent.KEYCODE_3, repeat = 20)
        until { rated() == 1 }
        assertFalse(round!!.revealed)
        press(KeyEvent.KEYCODE_SPACE)
        compose.runOnIdle { compose.activity.dispatchKeyEvent(KeyEvent(0, 30, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_3, 21, 0)) }
        compose.waitForIdle()

        assertTrue(round!!.revealed)
        assertFalse(round!!.storing)
        assertEquals(1, rated())
    }

    @Test
    fun `with Alt or Shift held none of them is an answer`() {
        begin()
        press(KeyEvent.KEYCODE_SPACE, SHIFT)
        press(KeyEvent.KEYCODE_SPACE, ALT)
        assertFalse(round!!.revealed)

        press(KeyEvent.KEYCODE_SPACE)
        for (held in listOf(SHIFT, ALT, META)) assertFalse(press(KeyEvent.KEYCODE_1, held))
        assertEquals(0, rated())
    }

    @Test
    fun `Space on a button presses the button`() {
        begin()
        val skip = compose.onNode(hasText(app.getString(R.string.cards_skip)) and hasClickAction())
        skip.performScrollTo().requestFocus()
        val card = round!!.card

        press(KeyEvent.KEYCODE_SPACE)

        until { round!!.card != card }
        assertFalse(round!!.revealed)
    }

    @Test
    fun `Esc sets the review aside as Back does`() {
        begin()

        assertTrue(press(KeyEvent.KEYCODE_ESCAPE))

        assertFalse(cards.state.value.open)
        assertTrue("it waits", round?.card != null)
        assertEquals(Destination.CARDS, compose.activity.shown)
    }
}

@Config(qualifiers = UNFOLDED_WITH_KEYBOARD, shadows = [WritingKeys::class])
class CardKeysUnfoldedTest : CardKeysTest()
