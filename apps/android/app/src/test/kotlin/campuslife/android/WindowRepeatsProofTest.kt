package campuslife.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.data.CachedRow
import campuslife.android.ui.DETAIL_PANE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/** What the two window tests that failed once each in CI press, many times over in one app, and how often it is out of sight. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WindowRepeatsProofTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Test
    fun agenda() {
        RuntimeEnvironment.setFontScale(2f)
        RuntimeEnvironment.setQualifiers("w411dp-h960dp")
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(CachedRow("item", ITEM, 1, ROW)) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.AGENDA)
            val agenda = app.graph.agenda
            compose.waitUntil(TIMEOUT) { agenda.list.value?.rows?.isNotEmpty() == true }
            compose.waitForIdle()
            runBlocking(Dispatchers.IO) {
                app.graph.db.openHelper.writableDatabase
                    .execSQL("CREATE TRIGGER disk_full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END")
            }
            app.graph.db.whileBusy {
                compose.runOnIdle {
                    agenda.creator.start()
                    agenda.creator.type { it.copy(title = TITLE.repeat(3)) }
                    agenda.creator.save()
                    agenda.creator.cancel()
                }
            }
            compose.waitUntil(TIMEOUT) { agenda.creator.lost.value != null }
            compose.waitForIdle()
            val area = compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
            )
            var missed = 0
            for (at in 1..TIMES) {
                compose.runOnIdle { agenda.check(agenda.list.value!!.rows.single()) }
                compose.waitUntil(TIMEOUT) { agenda.editor.failed.value.isNotEmpty() }
                compose.waitForIdle()
                val told = compose.onNodeWithText(app.getString(R.string.item_lost, TITLE))
                try {
                    told.assertIsDisplayed()
                } catch (failed: AssertionError) {
                    val scroll = area.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                    if (missed++ < 5) println("PROOF agenda $at: undo=${agenda.lastCheck.value} scrolled=${scroll.value()} of ${scroll.maxValue()} line=${told.fetchSemanticsNode().positionInRoot}")
                }
                // As it was before the check, for the next.
                compose.waitUntil(TIMEOUT) { agenda.lastCheck.value == null }
                compose.runOnIdle { agenda.editor.dismissFailed(ITEM) }
                area.performSemanticsAction(SemanticsActions.ScrollBy) { by -> by(0f, -10_000f) }
                compose.waitForIdle()
            }
            println("PROOF agenda: out of sight $missed of $TIMES")
            assertEquals(0, missed)
        }
    }

    @Test
    fun capture() {
        RuntimeEnvironment.setFontScale(2f)
        RuntimeEnvironment.setQualifiers("w750dp-h832dp")
        runBlocking(Dispatchers.IO) { app.graph.db.cache().put(HubRows.material(3, MATERIAL)) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.CAPTURE)
            compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(MATERIAL).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val toPairing = compose.onNode(hasText(app.getString(R.string.materials_to_pairing)) and hasClickAction() and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
            var early = 0
            var missed = 0
            for (at in 1..TIMES) {
                compose.onNodeWithContentDescription(app.getString(R.string.materials_open_named, MATERIAL)).performScrollTo().performClick()
                compose.waitForIdle()
                val then = app.graph.materialsModel.session.value?.step
                // As the test that failed looked for it, with no wait.
                if (runCatching { toPairing.performScrollTo().assertIsDisplayed() }.isFailure && early++ < 5) println("PROOF capture $at: with no wait step=$then")
                compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(app.getString(R.string.materials_to_pairing)).fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                if (runCatching { toPairing.performScrollTo().assertIsDisplayed() }.isFailure) missed++
                compose.runOnIdle { app.graph.materialsModel.close() }
                compose.waitForIdle()
            }
            println("PROOF capture: with no wait not there $early of $TIMES, after it $missed")
            assertEquals(0, missed)
        }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val TIMES = 400
        const val TITLE = "데이터 구조와 알고리즘 그리고 그 응용에 관한 아주 긴 이름의 보고서"
        const val MATERIAL = "1주차 데이터 구조와 알고리즘 강의 자료.pdf"
        const val ITEM = "00000004-0000-4000-8000-000000000004"
        const val ROW = """{"id":"$ITEM","kind":"task","schema_version":1,"title":"$TITLE",""" +
            """"fields":{"progress":"planned","reminders":["2026-03-04T01:00:00.000Z"]},"rev":1}"""
    }
}
