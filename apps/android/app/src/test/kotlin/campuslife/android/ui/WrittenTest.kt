package campuslife.android.ui

import android.database.sqlite.SQLiteFullException
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

@RunWith(AndroidJUnit4::class)
class WrittenTest {
    @Test
    fun `a full disk is the store's failure`() {
        assertEquals(Written.FAILED, written { throw SQLiteFullException("database or disk is full") })
    }

    /** Told to look at the storage, the user would look for what is not there. */
    @Test
    fun `a fault of the app is not told as the store's, and is logged`() {
        val fault = IllegalStateException("a fault of the app")

        assertNotEquals(Written.FAILED, written { throw fault })

        assertTrue(ShadowLog.getLogs().any { it.throwable === fault })
    }
}
