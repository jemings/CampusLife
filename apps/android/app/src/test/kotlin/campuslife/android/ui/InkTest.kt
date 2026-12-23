package campuslife.android.ui

import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.Ink.Extent
import campuslife.android.ui.Ink.Missing
import campuslife.android.ui.Ink.Said
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a page says of its handwriting (#17): one thing for each state its layers are in. */
class InkTest {
    private val drawn = Ink.Layer("drawn", "a", Ink.Copy(File("a")), null)
    private val broken = Ink.Layer("broken", "broken", Ink.Copy(BROKEN), null)
    private val offline = Missing.Unavailable(Reason.OFFLINE)

    private fun old(why: Missing) = Ink.Layer("old", "b", Ink.Copy(File("before")), why)

    private fun out(why: Missing) = Ink.Layer("out", "c", null, why)

    private fun said(vararg layers: Ink.Layer) = Ink.Page(layers.toList(), conflict = false).said(setOf(BROKEN))

    private fun check(vararg table: Pair<List<Ink.Layer>, Said?>) {
        for ((layers, says) in table) assertEquals("$layers", says, said(*layers.toTypedArray()))
    }

    @Test
    fun `a page says one thing of its handwriting, by what of it shows`() = check(
        listOf(drawn) to null,
        listOf(drawn, drawn) to null,
        listOf(old(Missing.NotDrawn)) to Said(Extent.BEFORE, Missing.NotDrawn),
        listOf(drawn, old(Missing.Coming)) to Said(Extent.BEFORE, Missing.Coming),
        listOf(old(Missing.TooMuch)) to Said(Extent.BEFORE, Missing.TooMuch),
        listOf(drawn, out(Missing.NotDrawn)) to Said(Extent.PART, Missing.NotDrawn),
        listOf(drawn, out(offline)) to Said(Extent.PART, offline),
        listOf(old(offline), out(Missing.NotDrawn)) to Said(Extent.PART, Missing.NotDrawn),
        listOf(drawn, broken) to Said(Extent.PART, Missing.Unreadable),
        listOf(broken) to Said(Extent.NONE, Missing.Unreadable),
        listOf(out(Missing.NotDrawn)) to Said(Extent.NONE, Missing.NotDrawn),
    )

    @Test
    fun `of several reasons the one the user can act on is told, and one that passes by itself last`() = check(
        listOf(old(Missing.Coming), old(offline)) to Said(Extent.BEFORE, offline),
        listOf(out(Missing.TooMuch), out(offline)) to Said(Extent.NONE, offline),
        listOf(out(Missing.NotAhead(Ink.Stop.METERED)), out(offline)) to Said(Extent.NONE, offline),
        listOf(out(Missing.TooMuch), out(Missing.NotAhead(Ink.Stop.METERED))) to Said(Extent.NONE, Missing.NotAhead(Ink.Stop.METERED)),
        listOf(broken, out(Missing.TooMuch)) to Said(Extent.NONE, Missing.TooMuch),
        listOf(out(Missing.NotDrawn), broken) to Said(Extent.NONE, Missing.Unreadable),
        listOf(out(Missing.Coming), out(Missing.NotDrawn)) to Said(Extent.NONE, Missing.NotDrawn),
    )

    /** What is fetched ahead may never come: its page says so, but for one on the screen, which is fetched. */
    @Test
    fun `while nothing is fetched ahead, a page off the screen says why its handwriting is not here`() {
        val ink = Ink((0..4).associateWith { Ink.Page(listOf(out(Missing.Coming)), conflict = false) })
        fun says(ink: Ink, page: Int) = ink.told(page, at = 0)?.said()?.why

        assertEquals(Missing.Coming, says(ink, 4))
        assertEquals(Missing.NotAhead(Ink.Stop.METERED), says(ink.copy(unreached = Ink.Stop.METERED), 4))
        assertEquals(Missing.NotAhead(Ink.Stop.NO_ROOM), says(ink.copy(ended = Ink.Stop.NO_ROOM), 4))
        assertEquals(Missing.NotAhead(Ink.Stop.CLEARED), says(ink.copy(unreached = Ink.Stop.METERED, ended = Ink.Stop.CLEARED), 4))
        assertEquals(Missing.Coming, says(ink.copy(unreached = Ink.Stop.METERED), 3))
        assertEquals(null, says(ink, 5))
    }

    private companion object {
        val BROKEN = File("broken")
    }
}
