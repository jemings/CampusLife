package campuslife.owner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BundlesTest {
    private fun changes(vararg sizes: Int): Map<String, ByteArray?> = sizes.withIndex().associate { (at, size) -> "$at" to if (size < 0) null else ByteArray(size) }

    private fun sizes(bundles: Bundles): List<Int> = generateSequence { bundles.next()?.size?.also { bundles.went() } }.toList()

    @Test
    fun `a request holds 500 changes and a million bytes, and a longer text goes alone`() {
        assertEquals(listOf(500, 500, 1), sizes(Bundles(changes(*IntArray(1001) { -1 }))))
        assertEquals(listOf(2, 1, 1, 2), sizes(Bundles(changes(500_000, 500_000, 1, 1_500_000, 3, 4))))
        assertNull(Bundles(emptyMap()).next())
    }

    @Test
    fun `what did not come through is halved down to one change, and nothing is left out`() {
        val bundles = Bundles(changes(*IntArray(9) { 10 }))
        val asked = mutableListOf<Int>()
        while (true) {
            asked += bundles.next()!!.size
            if (!bundles.halve()) break
        }
        assertEquals(listOf(9, 4, 2, 1), asked)
        assertEquals("0", bundles.next()!!.single().first)
        assertEquals(9, sizes(bundles).sum())

        // What goes has no length, and is halved by its number.
        val gone = Bundles(changes(-1, -1, -1, -1))
        assertTrue(gone.halve())
        assertEquals(listOf(2, 2), sizes(gone))
    }

    /** As after the rows of another phone: what goes comes first, and the texts after it are as many to a request as ever. */
    @Test
    fun `a request of deletions that is halved leaves the length of the texts after it`() {
        val bundles = Bundles(changes(*IntArray(600) { -1 }, *IntArray(1_000) { 450 }))
        assertTrue(bundles.halve())
        assertEquals(listOf(250, 250, 250, 250, 500, 100), sizes(bundles))

        // The one text is far down, and says as little of how long a request may be.
        val last = Bundles(changes(*IntArray(499) { -1 }, 10, *IntArray(1_000) { 450 }))
        assertTrue(last.halve())
        assertEquals(listOf(250, 250, 250, 250, 500), sizes(last))
    }

    @Test
    fun `requests grow back once four came through`() {
        val bundles = Bundles(changes(*IntArray(2000) { 1 }))
        assertTrue(bundles.halve())
        assertEquals(listOf(250, 250, 250, 250, 500, 500), sizes(bundles))

        val long = Bundles(changes(*IntArray(10) { 90_000 }, 200_000, 200_000, 200_000))
        assertTrue(long.halve())
        assertEquals("half the changes, and half the bytes", listOf(5, 5, 2, 1), sizes(long))
        assertFalse(Bundles(changes(5)).halve())
    }
}
