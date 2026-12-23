package campuslife.android

import campuslife.android.data.Mutants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Runs one test with one fault in the code: red where the test sees it. With none, each is green. */
@RunWith(Parameterized::class)
class MutantsTest(private val mutant: String, private val type: String, private val test: String) {
    @After
    fun mend() {
        System.clearProperty(Mutants.NOW)
    }

    @Test
    fun seen() {
        if (mutant != "none") System.setProperty(Mutants.NOW, mutant)
        val run = JUnitCore().run(Request.method(Class.forName(type), test))
        assertEquals("ran", 1, run.runCount)
        run.failures.firstOrNull()?.let { throw AssertionError("$mutant is seen: ${it.message}", it.exception) }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} - {1}.{2}")
        fun faults(): List<Array<Any?>> = listOf(
            arrayOf<Any?>("none", "campuslife.android.sync.MaterialFilesTest", "of the overlays fetched ahead the one of the page read next is not the first to go"),
            arrayOf<Any?>("none", "campuslife.android.ui.MaterialsInkTest", "without a network a page says so, and not that the network is metered"),
            arrayOf<Any?>("none", "campuslife.android.ui.MaterialsInkTest", "a document opened while the fetch of the one before has not ended knows that the network is metered"),
            arrayOf<Any?>("none", "campuslife.android.ui.MaterialsInkTest", "a document the user says yes to after a clear has its handwriting fetched ahead"),
            arrayOf<Any?>("none", "campuslife.android.ui.PdfViewTest", "before the feed was read, a document with some handwriting here says that more may come"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "theNextWriteGoesOverOneThatStands"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aDraftDoesNotPassAnotherDevicesValueThatWasWrittenOverAfterAConflict"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice over this device's own write that another device's value followed is a conflict still"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aChoiceThatWaitsAsARefusedOneGoesOutAgainGoesOverThat"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "an edit after another device put the old value back goes over that"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aDraftDoesNotPassTheSameValueWrittenAgain"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aDraftGoesOverAWriteThatStandsOnARefusedOne"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aChoiceOverTwoRefusedInTwoPassesGoesOverTheValueTheHubHas"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice pressed on the drawing of one the Hub then refused goes over what the Hub has"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "anUndoWhoseCheckGaveWayToAnotherDevicesValueWritesNothing"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "anUndoPutsBackWhatStandsUnderTheCheck"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aWriteWaitsForTheHubsAnswersToBeRead"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a choice of the old value goes out though the value the Hub kept instead is not here yet"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aChoiceGoesOutThoughOnlyAnotherDevicesValueMakesItOne"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "a check pressed twice on one drawing is stored once, and taken back"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "two writes are stored in the order they were pressed, whichever thread runs first"),
            arrayOf<Any?>("none", "campuslife.android.ui.CampusModelTest", "two editors saved one after the other are stored in that order, whichever thread runs first"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aCheckIsTheLastActUntilAnotherIsMade"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "reminders edited in a row on one drawing keep every edit, a due time moved among them"),
            arrayOf<Any?>("none", "campuslife.android.ui.WriteEndsTest", "aCheckIsTakenBackWhileItStands"),
            arrayOf<Any?>("none", "campuslife.android.campus.CampusTest", "an edit begun on one the Hub then refused goes over what the Hub has"),
            arrayOf<Any?>("ahead-first-out", "campuslife.android.sync.MaterialFilesTest", "of the overlays fetched ahead the one of the page read next is not the first to go"),
            arrayOf<Any?>("no-network-is-metered", "campuslife.android.ui.MaterialsInkTest", "without a network a page says so, and not that the network is metered"),
            arrayOf<Any?>("route-waits-for-fetch", "campuslife.android.ui.MaterialsInkTest", "a document opened while the fetch of the one before has not ended knows that the network is metered"),
            arrayOf<Any?>("clear-while-asked", "campuslife.android.ui.MaterialsInkTest", "a document the user says yes to after a clear has its handwriting fetched ahead"),
            arrayOf<Any?>("unknown-says-nothing", "campuslife.android.ui.PdfViewTest", "before the feed was read, a document with some handwriting here says that more may come"),
            arrayOf<Any?>("recorded-counts-as-taken", "campuslife.android.ui.WriteEndsTest", "theNextWriteGoesOverOneThatStands"),
            arrayOf<Any?>("conflict-counts-as-taken", "campuslife.android.ui.WriteEndsTest", "aDraftDoesNotPassAnotherDevicesValueThatWasWrittenOverAfterAConflict"),
            arrayOf<Any?>("starts-at-newest", "campuslife.android.ui.WriteEndsTest", "a choice over this device's own write that another device's value followed is a conflict still"),
            arrayOf<Any?>("sent-again-not-seen", "campuslife.android.ui.WriteEndsTest", "aChoiceThatWaitsAsARefusedOneGoesOutAgainGoesOverThat"),
            arrayOf<Any?>("mark-forgotten", "campuslife.android.ui.WriteEndsTest", "an edit after another device put the old value back goes over that"),
            arrayOf<Any?>("by-value-not-writer", "campuslife.android.ui.WriteEndsTest", "aDraftDoesNotPassTheSameValueWrittenAgain"),
            arrayOf<Any?>("refused-breaks-chain", "campuslife.android.ui.WriteEndsTest", "aDraftGoesOverAWriteThatStandsOnARefusedOne"),
            arrayOf<Any?>("one-refused-only", "campuslife.android.ui.WriteEndsTest", "aChoiceOverTwoRefusedInTwoPassesGoesOverTheValueTheHubHas"),
            arrayOf<Any?>("drawn-write-forgotten", "campuslife.android.ui.WriteEndsTest", "a choice pressed on the drawing of one the Hub then refused goes over what the Hub has"),
            arrayOf<Any?>("undo-of-refused", "campuslife.android.ui.WriteEndsTest", "anUndoWhoseCheckGaveWayToAnotherDevicesValueWritesNothing"),
            arrayOf<Any?>("undo-to-the-value-gone", "campuslife.android.ui.WriteEndsTest", "anUndoPutsBackWhatStandsUnderTheCheck"),
            arrayOf<Any?>("undo-by-value", "campuslife.android.ui.WriteEndsTest", "anUndoPutsBackWhatStandsUnderTheCheck"),
            arrayOf<Any?>("unreadable-says-nothing", "campuslife.android.ui.WriteEndsTest", "aWriteWaitsForTheHubsAnswersToBeRead"),
            arrayOf<Any?>("lost-choice-not-told", "campuslife.android.ui.WriteEndsTest", "a choice of the old value goes out though the value the Hub kept instead is not here yet"),
            arrayOf<Any?>("choice-there-by-own-only", "campuslife.android.ui.WriteEndsTest", "aChoiceGoesOutThoughOnlyAnotherDevicesValueMakesItOne"),
            arrayOf<Any?>("follows-what-is-shown", "campuslife.android.ui.WriteEndsTest", "a choice over this device's own write that another device's value followed is a conflict still"),
            arrayOf<Any?>("second-check-has-no-undo", "campuslife.android.ui.WriteEndsTest", "a check pressed twice on one drawing is stored once, and taken back"),
            arrayOf<Any?>("a-launch-for-each", "campuslife.android.ui.WriteEndsTest", "two writes are stored in the order they were pressed, whichever thread runs first"),
            arrayOf<Any?>("a-launch-for-each", "campuslife.android.ui.CampusModelTest", "two editors saved one after the other are stored in that order, whichever thread runs first"),
            arrayOf<Any?>("undo-stays-after-a-choice", "campuslife.android.ui.WriteEndsTest", "aCheckIsTheLastActUntilAnotherIsMade"),
            arrayOf<Any?>("reminders-as-drawn", "campuslife.android.ui.WriteEndsTest", "reminders edited in a row on one drawing keep every edit, a due time moved among them"),
            arrayOf<Any?>("due-moves-drawn-reminders", "campuslife.android.ui.WriteEndsTest", "reminders edited in a row on one drawing keep every edit, a due time moved among them"),
            arrayOf<Any?>("undo-stays-on-a-conflict", "campuslife.android.ui.WriteEndsTest", "aCheckIsTakenBackWhileItStands"),
            arrayOf<Any?>("undo-of-a-failed-check", "campuslife.android.ui.WriteEndsTest", "aCheckIsTakenBackWhileItStands"),
            arrayOf<Any?>("campus-without-mark", "campuslife.android.campus.CampusTest", "an edit begun on one the Hub then refused goes over what the Hub has"),
            arrayOf<Any?>("refused-breaks-chain", "campuslife.android.data.WriteOrdersTest", "alone, each write goes over the last choice that stands"),
            arrayOf<Any?>("starts-at-newest", "campuslife.android.data.WriteOrdersTest", "alone, each write goes over the last choice that stands"),
            arrayOf<Any?>("a-place-and-no-id", "campuslife.android.data.WriteOrdersTest", "across a changed epoch the last choice comes back, with no conflict"),
            arrayOf<Any?>("drawn-write-forgotten", "campuslife.android.data.WriteOrdersTest", "alone, each write goes over the last choice that stands"),
            arrayOf<Any?>("undo-to-the-value-gone", "campuslife.android.data.WriteOrdersTest", "alone, each write goes over the last choice that stands"),
            arrayOf<Any?>("follows-what-is-shown", "campuslife.android.data.WriteOrdersTest", "beside another device, no value unseen is written over and the last choice is not lost"),
        )
    }
}
