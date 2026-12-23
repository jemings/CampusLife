package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Which overlay lies on which page of a PDF, and in what order (#17; HARNESS "overlay"). */
@RunWith(AndroidJUnit4::class)
class HandwritingTest {
    private lateinit var db: CampusLifeDatabase
    private lateinit var handwriting: Handwriting

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
            .allowMainThreadQueries().build()
        handwriting = Handwriting(db)
    }

    @After
    fun close() = db.close()

    private fun put(vararg rows: CachedRow) = rows.forEach(db.cache()::put)

    private fun written(holds: (List<WrittenPage>) -> Boolean = { true }): List<WrittenPage> =
        runBlocking { withTimeout(10_000) { handwriting.observe(PDF).first(holds) } }

    @Test
    fun `the layers of a page lie in the order of their ids, each as the Hub drew its strokes`() {
        put(
            HubRows.layer(3, PDF, 2, blob(33)),
            HubRows.layer(1, PDF, 2, blob(31)),
            HubRows.layer(2, PDF, 5, blob(32)),
            HubRows.layer(4, blob(99), 1, blob(34)),
            HubRows.overlay(51, blob(31), blob(41)),
            HubRows.overlay(52, blob(32), blob(42)),
            HubRows.overlay(53, blob(33), blob(43)),
        )

        assertEquals(
            listOf(
                WrittenPage(1, listOf(WrittenLayer(id(1), blob(41)), WrittenLayer(id(3), blob(43))), conflict = false),
                WrittenPage(4, listOf(WrittenLayer(id(2), blob(42))), conflict = false),
            ),
            written(),
        )
    }

    @Test
    fun `both versions of a page in conflict lie on it, and an adopted original or an erased layer does not`() {
        put(
            HubRows.layer(1, PDF, 1, blob(31)),
            HubRows.layer(2, PDF, 1, blob(32), conflictOf = 1),
            HubRows.layer(3, PDF, 2, blob(33), adoptedBy = 4),
            HubRows.layer(4, PDF, 2, blob(34)),
            HubRows.layer(5, PDF, 3, blob(35), ink = false),
            HubRows.overlay(51, blob(31), blob(41)),
            HubRows.overlay(52, blob(32), blob(42)),
            HubRows.overlay(53, blob(33), blob(43)),
            HubRows.overlay(54, blob(34), blob(44)),
            HubRows.overlay(55, blob(35), blob(45)),
        )

        assertEquals(
            listOf(
                WrittenPage(0, listOf(WrittenLayer(id(1), blob(41)), WrittenLayer(id(2), blob(42))), conflict = true),
                WrittenPage(1, listOf(WrittenLayer(id(4), blob(44))), conflict = false),
            ),
            written(),
        )
    }

    /** The choice still waits on the iPad, though only one version has something to show. */
    @Test
    fun `a page in conflict says so though all of one version was erased`() {
        put(
            HubRows.layer(1, PDF, 1, blob(31)),
            HubRows.layer(2, PDF, 1, blob(32), conflictOf = 1, ink = false),
            HubRows.overlay(51, blob(31), blob(41)),
        )

        assertEquals(listOf(WrittenPage(0, listOf(WrittenLayer(id(1), blob(41))), conflict = true)), written())
    }

    @Test
    fun `a layer the Hub has not drawn as it is now is on its page without an overlay, until the overlay comes`() {
        put(HubRows.layer(1, PDF, 1, blob(32)), HubRows.overlay(51, blob(31), blob(41)))
        assertEquals(listOf(WrittenLayer(id(1), null)), written().single().layers)

        put(HubRows.overlay(52, blob(32), blob(42)))

        assertEquals(listOf(WrittenLayer(id(1), blob(42))), written { it.single().layers.single().overlay != null }.single().layers)
    }

    @Test
    fun `of the overlays of one layer the current one is drawn`() {
        put(
            HubRows.layer(1, PDF, 1, blob(31)),
            HubRows.overlay(52, blob(31), blob(42), on = "2026-03-03T05:00:00.000Z"),
            HubRows.overlay(53, blob(31), blob(43), on = "2026-03-02T05:00:00.000Z"),
        )

        assertEquals(blob(42), written().single().layers.single().overlay)
    }

    @Test
    fun `a layer that cannot be read is left out, and the rest still lie on their pages`() {
        put(
            HubRows.layer(1, PDF, 1, blob(31)),
            CachedRow("annotation_layer", id(2), 1, """{"id":"${id(2)}","target_blob_sha256":"$PDF","page_number":1}"""),
        )

        assertEquals(listOf(id(1)), written().single().layers.map { it.id })
    }

    private companion object {
        val PDF = "a3".repeat(32)

        fun blob(at: Int) = "%02x".format(at).repeat(32)
    }
}
