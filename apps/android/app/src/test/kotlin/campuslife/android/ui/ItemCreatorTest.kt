package campuslife.android.ui

import campuslife.wire.ItemData
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The create form's save against its store (#117 PR4 Fix 1 row 5): the form stays until the Items are stored, a store
 * that fails keeps it and says so, and a second press while one is being stored makes nothing.
 */
class ItemCreatorTest {
    private val scopes = mutableListOf<CoroutineScope>()
    private val stored = mutableListOf<List<ItemData>>()

    @After
    fun close() = scopes.forEach { it.cancel() }

    @Test
    fun `a save the store fails keeps the form as typed and says so, and the next one stores it`() {
        var full = true
        val creator = ItemCreator({ items -> if (full) throw IllegalStateException("disk full", IOException()) else items.also { stored += it }.map { "id" } }, scope(Dispatchers.Unconfined))
        typed(creator)

        creator.save()

        assertEquals("보고서", creator.draft.value?.title)
        assertEquals(true, creator.failed.value)
        assertEquals(false, creator.saving.value)
        assertEquals(emptyList<List<ItemData>>(), stored)

        full = false
        creator.save()
        assertEquals(1, stored.single().size)
        assertNull(creator.draft.value)
        assertEquals(false, creator.failed.value)
    }

    @Test
    fun `the form stays until its Items are stored, and a second press meanwhile stores nothing more`() {
        val held = Held()
        val creator = ItemCreator({ items -> items.also { stored += it }.map { "id" } }, scope(held))
        typed(creator)

        assertEquals(true, creator.save())
        assertEquals(false, creator.save())
        assertEquals("보고서", creator.draft.value?.title)
        assertEquals(true, creator.saving.value)

        held.runAll()
        assertEquals(1, stored.size)
        assertNull(creator.draft.value)
        assertEquals(false, creator.saving.value)
    }

    @Test
    fun `a form started anew while one is being stored is not closed by that save`() {
        val held = Held()
        val creator = ItemCreator({ items -> items.also { stored += it }.map { "id" } }, scope(held))
        typed(creator)
        creator.save()
        creator.cancel()
        creator.start()
        creator.type { it.copy(title = "다음") }

        held.runAll()

        assertEquals(1, stored.size)
        assertEquals("다음", creator.draft.value?.title)
    }

    private fun typed(creator: ItemCreator) {
        creator.start()
        creator.type { it.copy(title = "보고서", date = "2026-03-05", time = "10:00") }
    }

    private fun scope(dispatcher: CoroutineDispatcher) = CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    /** Runs what is dispatched to it only when told, as a store busy on another thread. */
    private class Held : CoroutineDispatcher() {
        private val blocks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            blocks += block
        }

        fun runAll() {
            while (blocks.isNotEmpty()) blocks.removeFirst().run()
        }
    }
}
