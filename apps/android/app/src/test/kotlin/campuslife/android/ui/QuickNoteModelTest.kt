package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** "빠른 기록" (#15 decision 6): what is typed stays until it is kept, as typed, and is kept once. */
@RunWith(AndroidJUnit4::class)
class QuickNoteModelTest {
    private val store = Held()
    private val scope = CoroutineScope(SupervisorJob() + store)
    private val kept = mutableListOf<String>()
    private var full = false
    private val model = QuickNoteModel(::keep, scope)

    private fun keep(text: String) {
        if (full) throw IOException("disk full")
        kept += text
    }

    @After
    fun close() = scope.cancel()

    @Test
    fun `a note is kept as it was typed, and the form closes empty`() {
        type("  내일 휴강\n")

        model.save()
        store.runAll()

        assertEquals(listOf("  내일 휴강\n"), kept)
        assertEquals(QuickNoteModel.State(kept = true), model.state.value)
        model.open()
        assertEquals(QuickNoteModel.State(open = true), model.state.value)
    }

    @Test
    fun `a note with no words is refused`() {
        for (blank in listOf("", "   ", "\n\t", "　")) {
            type(blank)
            assertFalse(model.state.value.savable)

            model.save()
            store.runAll()

            assertEquals(blank, model.state.value.text)
        }
        assertEquals(emptyList<String>(), kept)
    }

    /** A row that long is written and not read again, and every list with it fails. */
    @Test
    fun `a note longer than a row may hold is not stored, and stays as it was typed`() {
        val long = "가".repeat(100_001)
        type(long)
        assertTrue(model.state.value.tooLong)
        assertFalse(model.state.value.savable)

        model.save()
        store.runAll()

        assertEquals(emptyList<String>(), kept)
        assertEquals(long, model.state.value.text)
        type(long.dropLast(1))
        assertTrue(model.state.value.savable)
    }

    @Test
    fun `asked twice while it is stored, a note is kept once, and what is typed meanwhile is not taken`() {
        type("한 번만")

        model.save()
        model.save()
        model.type("한 번만 더")
        store.runAll()

        assertEquals(listOf("한 번만"), kept)
        assertEquals("", model.state.value.text)
    }

    @Test
    fun `a note the store fails to keep stays to be kept again, though the form closed meanwhile`() {
        full = true
        type("디스크가 가득")
        model.save()
        model.close()
        store.runAll()

        assertEquals(QuickNoteModel.State(text = "디스크가 가득", kept = false), model.state.value)

        full = false
        model.open()
        model.save()
        store.runAll()
        assertEquals(listOf("디스크가 가득"), kept)
    }

    @Test
    fun `the form closed and opened again has what was typed`() {
        type("쓰다 만 것")

        model.close()
        assertFalse(model.state.value.open)
        model.open()

        assertEquals("쓰다 만 것", model.state.value.text)
    }

    private fun type(text: String) {
        model.open()
        model.type(text)
    }
}
