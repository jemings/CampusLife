package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.StoreFolder.Damaged
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** How safe the user's data is, as the settings screen and home say it: the screen lock (decision 12) and damaged databases. */
@RunWith(AndroidJUnit4::class)
class SettingsModelTest {
    private var damaged = listOf<Damaged>()
    private var read = 0

    private fun model(secure: () -> Boolean = { true }, damaged: () -> List<Damaged> = { this.damaged }, unnamed: () -> Int = { 0 }) =
        SettingsModel(secure, damaged, { read++; this.damaged = this.damaged.map { it.copy(read = true) } }, unnamed, CoroutineScope(Dispatchers.Unconfined))

    @Test
    fun `a phone with no screen lock and a database moved aside are both told`() {
        damaged = listOf(FOUND)
        val model = model(secure = { false })

        model.load()

        assertEquals(SettingsModel.State(deviceSecure = false, damaged = listOf(FOUND)), model.state.value)
        assertEquals(listOf(damaged.first()), model.state.value.news)
    }

    @Test
    fun `what the user read of a damaged database is no news any more, and stays in the settings`() {
        damaged = listOf(FOUND)
        val model = model().also { it.load() }

        model.dismissDamaged()

        assertEquals(1, read)
        assertEquals(emptyList<Damaged>(), model.state.value.news)
        assertEquals(listOf(FOUND.copy(read = true)), model.state.value.damaged)
    }

    @Test
    fun `one that is found after the user read of another is news again`() {
        damaged = listOf(FOUND.copy(read = true))
        val model = model().also { it.load() }
        assertEquals(emptyList<Damaged>(), model.state.value.news)

        damaged = listOf(FOUND.copy(at = LATER), FOUND.copy(read = true))
        model.load()

        assertEquals(listOf(damaged.first()), model.state.value.news)
    }

    @Test
    fun `what cannot be read leaves the rest told`() {
        val model = model(secure = { false }, damaged = { throw IOException("unreadable") }, unnamed = { 2 })

        model.load()

        assertEquals(SettingsModel.State(deviceSecure = false, unnamed = 2), model.state.value)
    }

    private companion object {
        val LATER: Instant = Instant.parse("2026-03-05T01:00:00Z")
        val FOUND = Damaged(Instant.parse("2026-03-02T01:00:00Z"), read = false)
    }
}
