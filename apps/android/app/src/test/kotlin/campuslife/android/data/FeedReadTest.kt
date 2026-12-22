package campuslife.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class FeedReadTest {
    /** The query of the rows began before the cache was emptied, and they are read from the emptied one. */
    @Test
    fun `rows are not whole when the reading began again while they were asked for`() = runBlocking {
        val feed = MutableStateFlow(FeedRead.WHOLE)
        val rows = flow {
            feed.value = FeedRead.AGAIN
            emit(emptyList<String>())
        }

        assertEquals(FeedRead.AGAIN, feed.over(rows) { _, read -> read }.first())
    }
}
