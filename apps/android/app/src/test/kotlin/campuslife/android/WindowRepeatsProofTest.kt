package campuslife.android

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import campuslife.android.MainActivity.Destination
import campuslife.android.data.CachedRow
import campuslife.android.ui.DETAIL_PANE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/** The two window tests that failed once each in CI, as far as the line that failed, many times over, and what stood then. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WindowRepeatsProofTest(@Suppress("unused") private val at: Int) {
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
            compose.runOnIdle { agenda.check(agenda.list.value!!.rows.single()) }
            compose.waitUntil(TIMEOUT) { agenda.editor.failed.value.isNotEmpty() }
            compose.waitForIdle()
            val told = compose.onNodeWithText(app.getString(R.string.item_lost, TITLE))
            try {
                told.assertIsDisplayed()
            } catch (failed: AssertionError) {
                val area = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).fetchSemanticsNodes().first()
                val scroll = area.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                println("PROOF agenda: undo=${agenda.lastCheck.value} scrolled=${scroll?.value?.invoke()} of ${scroll?.maxValue?.invoke()} line=${told.fetchSemanticsNode().positionInRoot}")
                throw failed
            }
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
            compose.onNodeWithContentDescription(app.getString(R.string.materials_open_named, MATERIAL)).performScrollTo().performClick()
            compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(app.getString(R.string.materials_to_pairing)).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val toPairing = compose.onNode(hasText(app.getString(R.string.materials_to_pairing)) and hasClickAction() and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
            try {
                toPairing.performScrollTo().assertIsDisplayed()
            } catch (failed: AssertionError) {
                val then = app.graph.materialsModel.session.value?.step
                compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(app.getString(R.string.materials_to_pairing))).fetchSemanticsNodes().isNotEmpty() }
                println("PROOF capture: step=$then and there a moment later")
                throw failed
            }
        }
    }

    companion object {
        private const val TIMEOUT = 10_000L
        private const val TITLE = "데이터 구조와 알고리즘 그리고 그 응용에 관한 아주 긴 이름의 보고서"
        private const val MATERIAL = "1주차 데이터 구조와 알고리즘 강의 자료.pdf"
        private const val ITEM = "00000004-0000-4000-8000-000000000004"
        private const val ROW = """{"id":"$ITEM","kind":"task","schema_version":1,"title":"$TITLE",""" +
            """"fields":{"progress":"planned","reminders":["2026-03-04T01:00:00.000Z"]},"rev":1}"""

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun times(): List<Array<Any>> = (1..250).map { arrayOf<Any>(it) }
    }
}
