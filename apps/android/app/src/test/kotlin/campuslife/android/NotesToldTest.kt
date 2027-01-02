package campuslife.android

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.data.BlobFiles
import campuslife.android.data.EntityRef
import campuslife.android.data.NoteDraft
import campuslife.android.data.NoteText
import campuslife.android.data.Notes
import campuslife.android.data.Review
import campuslife.android.data.emptyFolder
import campuslife.android.search.Shelf
import campuslife.android.ui.CREATE_BODY
import campuslife.android.ui.NOTES_LIST
import campuslife.android.ui.NOTE_BODY
import campuslife.android.ui.SEARCH_FIELD
import campuslife.android.ui.WHOLE_TEXT
import campuslife.wire.DateValue
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import java.io.File
import java.time.Instant
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/** What "노트" says when a note could not be stored, was changed or was thrown away, and what each of its buttons does. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotesToldTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val graph get() = app.graph
    private val body = hasTestTag(NOTE_BODY)

    @Before
    fun started() {
        RuntimeEnvironment.setQualifiers("w411dp-h960dp")
        awaitUpkeep()
    }

    private fun says(text: Int) = hasText(app.getString(text))

    private fun button(text: Int) = (says(text) or hasContentDescription(app.getString(text))) and hasClickAction()

    private fun on(what: SemanticsMatcher) = compose.run {
        waitUntil(10_000) { onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
        onNode(what)
    }

    private fun gone(what: SemanticsMatcher) = compose.waitUntil(10_000) { compose.onAllNodes(what).fetchSemanticsNodes().isEmpty() }

    private fun <T> offMain(read: () -> T): T {
        var found: Result<T>? = null
        thread { found = runCatching(read) }.join()
        return found!!.getOrThrow()
    }

    private fun stored(): List<String> = offMain { graph.items.items().filter { it.kind == ItemKind.NOTE }.map { it.row["body"].toString().trim('"') } }.sorted()

    private fun until(vararg bodies: String) = compose.waitUntil(10_000) { stored() == bodies.toList() }

    private fun note() = offMain { Shelf(app).item(ItemKind.NOTE, "힙", body = "처음") }

    private fun elsewhere(id: String, text: String) = offMain {
        Notes(graph.owner, emptyFolder()).run { store(NoteDraft(id, NoteText("힙", text), (standing(id) as Notes.Standing.Here).text)) }
    }

    /** Has the rows take nothing, as a full disk does, or takes that away. */
    private fun fill(isFull: Boolean) = offMain {
        graph.db.openHelper.writableDatabase.execSQL(
            if (isFull) "CREATE TRIGGER disk_full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END" else "DROP TRIGGER disk_full",
        )
    }

    /** Has no draft of the note [id] be written, or takes that away. */
    private fun block(id: String, isBlocked: Boolean) = File(app.filesDir, "${AppGraph.NOTE_DRAFTS}/$id.json.partial").let {
        if (isBlocked) check(File(it, "가득").mkdirs()) else it.deleteRecursively()
    }

    private fun inNote(act: () -> Unit) = ActivityScenario.launch(MainActivity::class.java).use {
        compose.goTo(Destination.NOTES)
        on(hasText("힙") and hasClickAction()).performClick()
        on(body).performClick().performTextInput(" 내 글")
        act()
    }

    private fun inChanged(act: (id: String) -> Unit) = note().let { id ->
        inNote {
            elsewhere(id, "다른 글")
            on(says(R.string.note_changed))
            act(id)
        }
    }

    @Test
    fun `새 노트로 저장 leaves the note as it was changed, and is one however often it is pressed`() = inChanged {
        on(button(R.string.note_as_new)).performTouchInput { doubleClick() }

        until("다른 글", "처음 내 글")
        gone(says(R.string.note_changed))
        on(body).assertTextContains("처음 내 글").performTextInput(" 더")
        on(button(R.string.note_close)).performClick()
        until("다른 글", "처음 내 글 더")
    }

    @Test
    fun `여기 적은 글로 바꾸기 puts what is typed in the place of the other`() = inChanged {
        on(button(R.string.note_overwrite)).performClick()

        until("처음 내 글")
        gone(says(R.string.note_changed))
        on(body).assertTextContains("처음 내 글")
    }

    @Test
    fun `a changed note closed waits at the top of the list, and opens with its question`() = inChanged {
        on(button(R.string.note_close)).performClick()
        on(says(R.string.note_waits) and hasText("힙") and hasAnyAncestor(hasTestTag(NOTES_LIST))).performClick()

        on(body).assertTextContains("처음 내 글")
        on(says(R.string.note_changed))
        assertEquals(listOf("다른 글"), stored())
    }

    @Test
    fun `복원 takes a note out of the trash, and what was typed goes on`() = note().let { id ->
        inNote {
            offMain { graph.items.delete(EntityRef(MutableEntity.ITEM, id)) }
            on(says(R.string.note_trashed))
            gone(button(R.string.trash_throw))

            on(button(R.string.trash_restore)).performClick()

            gone(says(R.string.note_trashed))
            on(button(R.string.trash_throw))
            on(button(R.string.item_save)).performClick()
            until("처음 내 글")
        }
    }

    @Test
    fun `a note that cannot be stored is said not to be, and what is typed is on the screen until it can`() = note().let { id ->
        inNote {
            fill(true)
            on(button(R.string.item_save)).performClick()
            on(says(R.string.note_not_stored))
            gone(says(R.string.note_stored))

            block(id, true)
            on(body).performTextInput(" 더")
            on(says(R.string.note_not_kept))
            gone(says(R.string.note_not_stored))
            on(button(R.string.item_save)).performClick()
            on(says(R.string.note_not_kept))
            gone(says(R.string.note_stored))
            on(body).assertTextContains("처음 내 글 더")

            // A draft that can be written again is enough for the words to outlive the screen.
            block(id, false)
            on(body).performTextInput("!")
            gone(says(R.string.note_not_kept))
            fill(false)
            on(button(R.string.item_save)).performClick()
            on(says(R.string.note_stored))
            until("처음 내 글 더!")
        }
    }

    @Test
    fun `a new note that could not be made of it is said not to be, over the question that stays`() = inChanged { id ->
        block(id, true)
        on(button(R.string.note_as_new)).performClick()
        on(says(R.string.note_not_kept))
        on(says(R.string.note_changed))
        assertEquals(listOf("다른 글"), stored())

        block(id, false)
        fill(true)
        on(button(R.string.note_as_new)).performClick()
        on(says(R.string.note_not_stored))
        fill(false)
        on(button(R.string.item_save)).performClick()
        until("다른 글", "처음 내 글")
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test
    fun `the user's own words undone show what the note says, and closing leaves that`() = inChanged {
        compose.runOnIdle { graph.notes.open.value!!.body.undoState.undo() }
        on(body and hasText("다른 글"))
        gone(says(R.string.note_changed))
        on(button(R.string.note_close)).performClick()

        Thread.sleep(1_200)
        assertEquals(listOf("다른 글"), stored())
    }

    /** One with a date is in "할 일" too, and its form there is another place where its words change (D62). */
    @Test
    fun `a note with a date changed in 할 일 is so where it is open`() {
        val date = DateValue.At(Instant.parse("2026-03-04T14:00:00Z"))
        val id = offMain { graph.items.create(ItemData(ItemKind.NOTE, "힙", body = "처음", dueAt = date, fields = JsonObject(emptyMap()))) }
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            compose.goTo(Destination.NOTES)
            on(hasText("힙") and hasClickAction()).performClick()
            on(body).assertTextContains("처음")
            app.onActivity { it.openItem(id) }
            on(button(R.string.item_edit)).performScrollTo().performClick()
            on(hasTestTag(CREATE_BODY)).performScrollTo().performTextReplacement("할 일에서 고친 글")
            on(button(R.string.item_save)).performScrollTo().performClick()
            until("할 일에서 고친 글")

            compose.goTo(Destination.NOTES)
            on(body and hasText("할 일에서 고친 글")).performClick().performTextInput(" 더")
            on(button(R.string.note_close)).performClick()
            until("할 일에서 고친 글 더")

            // Typed on here as the form stores its own.
            on(hasText("힙") and hasClickAction()).performClick()
            on(body).performClick().performTextInput(" 여기 글")
            val shown = offMain { graph.items.items().single() }
            compose.runOnIdle {
                graph.agenda.creator.change(shown)
                graph.agenda.creator.type { it.copy(body = "폼의 글") }
                graph.agenda.creator.save()
            }
            on(says(R.string.note_changed))
            on(body).assertTextContains("할 일에서 고친 글 더 여기 글")
            assertEquals(listOf("폼의 글"), stored())
        }
    }

    @Test
    fun `a note made of a text longer than a note takes offers the whole of it, as a task does`() {
        offMain {
            val shared = Shelf(app).shared("가".repeat(120_000))
            Review(graph.owner, BlobFiles(File(app.filesDir, AppGraph.BLOBS))).makeItem(shared, "긴 글", ItemKind.NOTE)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.NOTES)
            on(hasText("긴 글") and hasClickAction()).performClick()
            on(button(R.string.words_original)).performClick()
            on(hasTestTag(WHOLE_TEXT))
            compose.runOnIdle { it.onActivity { shown -> shown.onBackPressedDispatcher.onBackPressed() } }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            on(button(R.string.search)).performClick()
            on(hasTestTag(SEARCH_FIELD)).performTextReplacement("긴 글")
            on(hasText("긴 글") and hasClickAction() and !hasSetTextAction()).performClick()
            on(button(R.string.words_original))
        }
    }
}
