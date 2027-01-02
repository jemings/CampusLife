package campuslife.android.search

import android.content.Intent
import android.os.Bundle
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.agenda.ItemChange
import campuslife.android.agenda.ItemCreate
import campuslife.android.awaitUpkeep
import campuslife.android.data.EntityRef
import campuslife.android.data.UserData
import campuslife.android.goTo
import campuslife.android.ui.CREATE_SAVE
import campuslife.android.ui.CREATE_TITLE
import campuslife.android.ui.ITEM_SCREEN
import campuslife.wire.MutableEntity
import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * An Item open in "할 일" with a form half typed over it, and changed in the search. However the search is left, the tab is as
 * it is when the same is done there: the Item closed and opened again, and "고치기" pressed.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = SearchRig.FOLDED)
class SearchSameItemTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val rig = SearchRig(compose, app)
    private val graph get() = app.graph

    /** How the search is left; on the tab, what is done there instead. */
    private enum class Left { BY_BACK, BY_DESTINATION, BY_DEATH }

    /** What the form has: its title, its due date and its reminders. */
    private data class Typed(val title: String, val date: String, val reminders: List<String>)

    /** What the tab shows at the end, and what is stored as the form that is open there is saved. */
    private data class Seen(val isOpen: Boolean, val form: Typed?, val waits: List<Typed>, val stored: Typed?)

    @Before
    fun open() = awaitUpkeep()

    private fun begin() = ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app)))

    private fun text(id: Int) = hasText(app.getString(id))

    private fun shown(saved: Bundle? = null, work: (ActivityController<MainActivity>) -> Unit) {
        val screen = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).let { if (saved == null) it.setup() else it.setup(saved) }
        try {
            work(screen)
        } finally {
            if (!screen.get().isDestroyed) screen.pause().stop().destroy()
        }
    }

    private fun back(screen: ActivityController<MainActivity>) {
        screen.get().onBackPressedDispatcher.onBackPressed()
        compose.waitForIdle()
    }

    private fun ref(id: String) = EntityRef(MutableEntity.ITEM, id)

    private fun view(id: String): UserData.ItemView? = graph.agenda.items.value?.firstOrNull { it.id == id }

    private fun typedOf(draft: ItemCreate.Draft) = Typed(draft.title, draft.date, draft.reminders.map(Instant::toString).sorted())

    private fun untilStored(id: String, holds: (Typed?) -> Boolean) {
        rig.until { holds(view(id)?.let { typedOf(ItemChange.draftOf(it)) }) }
        compose.waitForIdle()
    }

    private fun throwAway(id: String) {
        compose.onNode(text(R.string.trash_throw)).performScrollTo()
        rig.press(text(R.string.trash_throw))
        rig.until { view(id) == null }
        compose.waitForIdle()
    }

    private val changes: Map<String, (String) -> Unit> = mapOf(
        "a reminder added" to { id ->
            compose.runOnIdle {
                graph.agenda.editor.typeReminder(id, "2027-03-02", "10:00")
                graph.agenda.editor.addReminder(view(id)!!)
            }
            untilStored(id) { it!!.reminders.isNotEmpty() }
        },
        "the due time changed" to { id ->
            compose.runOnIdle {
                graph.agenda.editor.startDue(view(id)!!)
                graph.agenda.editor.typeDue("2027-03-07", "18:00")
                graph.agenda.editor.saveDue(view(id)!!)
            }
            untilStored(id) { it!!.date == "2027-03-07" }
            rig.until { graph.agenda.editor.due.value == null }
        },
        "the title changed on its form" to { id ->
            rig.press(text(R.string.item_edit))
            rig.waitFor(hasTestTag(CREATE_TITLE))
            compose.onNode(hasTestTag(CREATE_TITLE)).performTextReplacement("트리 보고서")
            compose.onNode(hasTestTag(CREATE_SAVE)).performScrollTo()
            rig.press(hasTestTag(CREATE_SAVE))
            untilStored(id) { it!!.title == "트리 보고서" }
            rig.until { graph.agenda.creator.savingForm.value == null }
            rig.waitFor(hasTestTag(ITEM_SCREEN))
        },
        "the title changed under it" to { id ->
            offMain { graph.items.patch(ref(id), graph.items.drawn(ref(id), setOf("title"))!!) { mapOf("title" to JsonPrimitive("트리 발표")) } }
            untilStored(id) { it!!.title == "트리 발표" }
        },
        "trashed" to ::throwAway,
        "trashed and restored" to { id ->
            throwAway(id)
            offMain { graph.items.restore(ref(id)) }
            untilStored(id) { it != null }
        },
        "deleted for good" to { id ->
            throwAway(id)
            graph.trash.deleteForGood(setOf(id))
            rig.until { graph.agenda.creator.typed().isEmpty() }
        },
    )

    /** The Item open in "할 일" with its form typed on, [change] done in the search or on the tab, and that [left]. */
    private fun seen(change: String, left: Left, inSearch: Boolean): Seen {
        begin()
        awaitUpkeep()
        var id = ""
        offMain { id = Shelf(app).task("트리 과제") }
        var seen: Seen? = null
        val saved = Bundle()
        shown { screen ->
            compose.goTo(Destination.AGENDA)
            rig.until { view(id) != null }
            compose.runOnIdle { graph.agenda.open(id) }
            rig.press(text(R.string.item_edit))
            rig.waitFor(hasTestTag(CREATE_TITLE))
            compose.onNode(hasTestTag(CREATE_TITLE)).performTextInput(" 급함")
            compose.runOnIdle {
                graph.agenda.creator.typeReminder("2027-03-01", "09:00")
                graph.agenda.creator.addReminder()
            }
            if (inSearch) {
                rig.search("트리")
                rig.press("트리 과제")
            } else {
                back(screen)
            }
            rig.waitFor(hasTestTag(ITEM_SCREEN))

            changes.getValue(change)(id)

            if (!inSearch && view(id) != null && graph.agenda.openItem.value == id && id in graph.agenda.creator.waiting.value) {
                rig.press(text(R.string.item_edit))
                rig.waitFor(hasTestTag(CREATE_TITLE))
            }
            when (left) {
                Left.BY_BACK -> while (graph.search.searching.value) back(screen)
                Left.BY_DESTINATION -> compose.goTo(Destination.CAPTURE)
                Left.BY_DEATH -> screen.pause().stop().saveInstanceState(saved).destroy()
            }
            if (left != Left.BY_DEATH) seen = onTheTab(id)
        }
        if (left == Left.BY_DEATH) {
            begin()
            shown(saved) { seen = onTheTab(id) }
        }
        offMain { graph.items.item(id)?.let { graph.items.delete(ref(id)) } }
        return seen!!
    }

    private fun onTheTab(id: String): Seen {
        compose.goTo(Destination.AGENDA)
        rig.until { graph.agenda.items.value != null }
        // The forms and what was open come back beside the screen, and nothing tells that none does.
        Thread.sleep(300)
        compose.waitForIdle()
        val form = graph.agenda.creator.form.value?.let { typedOf(it.draft) }
        val isOpen = graph.agenda.openItem.value == id
        val waits = graph.agenda.creator.waiting.value.values.map { typedOf(it.draft) }
        if (form != null) {
            compose.runOnIdle { graph.agenda.creator.save() }
            rig.until { graph.agenda.creator.savingForm.value == null }
            Thread.sleep(300)
            compose.waitForIdle()
        }
        return Seen(isOpen, form, waits, view(id)?.let { typedOf(ItemChange.draftOf(it)) })
    }

    private fun holds(change: String, expected: Seen) {
        val wrong = Left.entries.flatMap { left -> listOf(false, true).map { inSearch -> Triple(left, if (inSearch) "search" else "tab", seen(change, left, inSearch)) } }
            .filter { it.third != expected }
        assertEquals("", wrong.joinToString("\n"))
    }

    private val first = "2027-03-01T00:00:00Z"
    private val second = "2027-03-02T01:00:00Z"
    private val typed = Typed("트리 과제 급함", "", listOf(first))

    @Test
    fun `a reminder added is on the form and stays as it is saved`() {
        val both = typed.copy(reminders = listOf(first, second))
        holds("a reminder added", Seen(isOpen = true, form = both, waits = emptyList(), stored = both))
    }

    @Test
    fun `a due time changed is on the form and stays as it is saved`() {
        val due = typed.copy(date = "2027-03-07")
        holds("the due time changed", Seen(isOpen = true, form = due, waits = emptyList(), stored = due))
    }

    @Test
    fun `a form saved is open no more, and its Item is`() {
        holds("the title changed on its form", Seen(isOpen = true, form = null, waits = emptyList(), stored = typed.copy(title = "트리 보고서")))
    }

    @Test
    fun `a title changed under the form gives way to the one typed`() {
        holds("the title changed under it", Seen(isOpen = true, form = typed, waits = emptyList(), stored = typed))
    }

    @Test
    fun `what is in the trash is not open, and what was typed for it waits`() {
        holds("trashed", Seen(isOpen = false, form = null, waits = listOf(typed), stored = null))
    }

    @Test
    fun `what is back from the trash is in the list, and what was typed for it waits`() {
        holds("trashed and restored", Seen(isOpen = false, form = null, waits = listOf(typed), stored = Typed("트리 과제", "", emptyList())))
    }

    @Test
    fun `what is deleted for good is not open, and nothing typed for it is left`() {
        holds("deleted for good", Seen(isOpen = false, form = null, waits = emptyList(), stored = null))
    }
}
