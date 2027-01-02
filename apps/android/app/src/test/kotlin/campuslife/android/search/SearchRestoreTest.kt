package campuslife.android.search

import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.awaitUpkeep
import campuslife.wire.ItemKind
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.util.ReflectionHelpers

/** The words typed and what is open are there again after the screen or the process is made anew. */
@RunWith(AndroidJUnit4::class)
class SearchRestoreTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()

    @Before
    fun open() = awaitUpkeep()

    @Test
    fun `the search, its words and what is open come back after the process is gone`() {
        var note = ""
        offMain { note = Shelf(app).note("트리 메모") }
        val first = launched()
        val saved = Bundle()
        try {
            offMain { Shelf(app).answer("트리") }
            app.graph.search.open(Hit.keyOf(Hit.What.QUICK_NOTE, note))
            first.pause().stop()
            first.saveInstanceState(saved)
        } finally {
            first.destroy()
        }
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app)))

        val again = launched(saved)
        try {
            assertTrue(app.graph.search.searching.value)
            assertEquals("트리", app.graph.search.words.value)
            val open = runBlocking { withTimeout(10_000) { app.graph.search.open.filterNotNull().first() } }
            assertEquals(note, open.id)
        } finally {
            again.pause().stop().destroy()
        }
    }

    /** Its words are read after the rows: it is waited for, not taken for gone. */
    @Test
    fun `shared words that were open are open again after the process is gone`() {
        offMain { Shelf(app).shared("트리 글") }
        val first = launched()
        val saved = Bundle()
        var id = ""
        try {
            offMain { id = Shelf(app).answer("트리").hits.single().id }
            app.graph.search.open(Hit.keyOf(Hit.What.SHARED, id))
            first.pause().stop()
            first.saveInstanceState(saved)
        } finally {
            first.destroy()
        }
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app)))

        val again = launched(saved)
        try {
            val open = runBlocking { withTimeout(10_000) { app.graph.search.open.filterNotNull().first() } }
            assertEquals(id, open.id)
        } finally {
            again.pause().stop().destroy()
        }
    }

    @Test
    fun `the words stay as the screen is made again, and a screen left has none saved`() {
        val controller = launched()
        try {
            offMain { Shelf(app).item(ItemKind.NOTE, "트리") }
            offMain { Shelf(app).answer("트리") }
            controller.recreate()
            assertEquals("트리", app.graph.search.words.value)

            controller.get().openItem("00000004-0000-4000-8000-000000000004")

            assertFalse(app.graph.search.searching.value)
            val saved = Bundle()
            controller.saveInstanceState(saved)
            assertFalse(saved.containsKey("search"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun launched(saved: Bundle? = null) =
        Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java))
            .let { if (saved == null) it.setup() else it.setup(saved) }

    /** Room refuses the main thread. */
    private fun offMain(work: () -> Unit) {
        var failure: Throwable? = null
        thread { failure = runCatching(work).exceptionOrNull() }.join()
        failure?.let { throw it }
    }
}
