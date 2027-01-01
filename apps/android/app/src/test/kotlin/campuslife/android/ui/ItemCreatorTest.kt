package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.agenda.ItemCreate
import campuslife.android.data.UserData
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The create form's save against its store (#117 PR4 Fix 1 row 5, #205): the form stays until the Items are stored, a
 * store that fails says so on the form it was pressed on or, that form closed, on the tab, and while a save is stored
 * its form takes no typing and a second press makes nothing.
 */
@RunWith(AndroidJUnit4::class)
class ItemCreatorTest {
    private val scopes = mutableListOf<CoroutineScope>()
    private val stored = mutableListOf<List<ItemData>>()

    @After
    fun close() = scopes.forEach { it.cancel() }

    @Test
    fun `a save the store fails keeps the form as typed and says so, and the next one stores it`() {
        var full = true
        val creator = ItemCreator({ items, _ -> if (full) throw IllegalStateException("disk full", IOException()) else items.also { stored += it }.map { "id" } }, scope(Dispatchers.Unconfined))
        typed(creator)

        creator.save()

        assertEquals("보고서", creator.form.value?.draft?.title)
        assertEquals(true, creator.form.value?.failed)
        assertNull(creator.savingForm.value)
        assertEquals(emptyList<List<ItemData>>(), stored)

        full = false
        creator.save()
        assertEquals(1, stored.single().size)
        assertNull(creator.form.value)
    }

    @Test
    fun `the form stays until its Items are stored, and a second press meanwhile stores nothing more`() {
        val held = Held()
        val creator = ItemCreator({ items, _ -> items.also { stored += it }.map { "id" } }, scope(held))
        typed(creator)

        assertEquals(true, creator.save())
        assertEquals(false, creator.save())
        assertEquals("보고서", creator.form.value?.draft?.title)
        assertEquals(creator.form.value?.id, creator.savingForm.value)

        held.runAll()
        assertEquals(1, stored.size)
        assertNull(creator.form.value)
        assertNull(creator.savingForm.value)
    }

    @Test
    fun `a form started anew while one is being stored is not closed by that save, and takes typing`() {
        val held = Held()
        val creator = ItemCreator({ items, _ -> items.also { stored += it }.map { "id" } }, scope(held))
        typed(creator)
        creator.save()
        creator.cancel()
        creator.start()
        creator.type { it.copy(title = "다음") }

        held.runAll()

        assertEquals(1, stored.size)
        assertEquals("다음", creator.form.value?.draft?.title)
    }

    @Test
    fun `a save that fails after its form was cancelled says so on the tab, and the next form starts with no failure`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        typed(creator)
        creator.save()
        creator.cancel()

        held.runAll()
        creator.start()

        assertEquals(false, creator.form.value?.failed)
        assertEquals(ItemCreator.Lost("보고서", 1), creator.lost.value)
    }

    @Test
    fun `a save that fails while a form started anew is open says so on the tab, not on that form`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        repeating(creator)
        creator.save()
        creator.cancel()
        creator.start()
        creator.type { it.copy(title = "다음") }

        held.runAll()

        assertEquals(false, creator.form.value?.failed)
        assertEquals("다음", creator.form.value?.draft?.title)
        assertEquals(ItemCreator.Lost("동아리", 2), creator.lost.value)
    }

    @Test
    fun `what is typed while the form's save is stored is not taken, and the form closes once it is stored`() {
        val held = Held()
        val creator = ItemCreator({ items, _ -> items.also { stored += it }.map { "id" } }, scope(held))
        typed(creator)
        creator.typeReminder("2026-03-05", "08:00")
        creator.addReminder()
        val reminder = Instant.parse("2026-03-04T23:00:00Z")
        creator.save()

        creator.type { it.copy(title = "고친 제목") }
        creator.removeReminder(reminder)
        creator.typeReminder("2026-03-05", "09:00")
        creator.addReminder()

        assertEquals("보고서", creator.form.value?.draft?.title)
        assertEquals(listOf(reminder), creator.form.value?.draft?.reminders)
        assertEquals(ItemCreator.Reminder(), creator.form.value?.reminder)
        held.runAll()
        assertEquals("보고서", stored.single().single().title)
        assertNull(creator.form.value)
    }

    @Test
    fun `a save that fails on its open form says so there and lets it be typed again`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        typed(creator)
        creator.save()

        held.runAll()
        creator.type { it.copy(title = "보고서 2") }

        assertEquals(true, creator.form.value?.failed)
        assertEquals("보고서 2", creator.form.value?.draft?.title)
        assertNull(creator.lost.value)
    }

    @Test
    fun `a lost save stays through the form cleared and another opened, and ends with 닫기`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        typed(creator)
        creator.save()
        creator.cancel()
        held.runAll()

        creator.start()
        creator.clear()
        creator.start()

        assertEquals(ItemCreator.Lost("보고서", 1), creator.lost.value)
        creator.dismissLost()
        assertNull(creator.lost.value)
    }

    /** The form says it failed a moment before the save says it ended. */
    @Test
    fun `a form set aside just as its save fails comes back`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        typed(creator)
        creator.save()
        var storing: Long? = null
        scope(Dispatchers.Unconfined).launch {
            creator.form.first { it?.failed == true }
            storing = creator.savingForm.value
            creator.setAside()
        }

        held.runAll()

        assertEquals("the save is still named", true, storing != null)
        creator.start()
        assertEquals("보고서", creator.form.value?.draft?.title)
    }

    /** A form is over an Item that is deleted for good, and a card's over a lecture that is (D55). */
    @Test
    fun `what is typed over an Item that is gone for good is forgotten, and a card for a lecture that is keeps its words alone`() {
        val creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        val (gone, here) = listOf("gone", "here").map { UserData.ItemView(it, ItemKind.TASK, buildJsonObject { put("title", "할 일 $it") }) }
        for (view in listOf(gone, here)) {
            creator.change(view)
            creator.type { it.copy(body = "typed") }
        }
        creator.start(ItemCreate.CARD.copy(lecture = ItemCreate.OfLecture("lecture", "트리")))
        creator.type { it.copy(title = "루트란?") }

        creator.forget { it == "here" }

        assertEquals(listOf(null, "here"), creator.typed().map { it.of?.id })
        assertEquals(listOf<Any?>("루트란?", null), creator.form.value?.draft?.run { listOf(title, lecture) })
        creator.forget { false }
        assertEquals(listOf<String?>(null), creator.typed().map { it.of?.id })
    }

    private fun typed(creator: ItemCreator) {
        creator.start()
        creator.type { it.copy(title = "보고서", date = "2026-03-05", time = "10:00") }
    }

    /** Two Mondays of a weekly event. */
    private fun repeating(creator: ItemCreator) {
        creator.start()
        creator.type {
            it.copy(title = "동아리", repeat = true, weekdays = setOf(1), start = "18:00", end = "20:00", from = "2026-03-02", until = "2026-03-09")
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun full(items: List<ItemData>, about: String?): List<String> = throw IllegalStateException("disk full ahead of ${items.size}", IOException())

    private fun scope(dispatcher: CoroutineDispatcher) = CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }
}
