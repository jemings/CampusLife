package campuslife.android.data

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** An export's write (#76 PR2): the copy's bytes go whole to the document the user chose. */
@RunWith(AndroidJUnit4::class)
class DocumentWriterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver

    @Test
    fun `the copy is written whole to the document`() {
        val bytes = "슬라이드 4주차".repeat(10_000).toByteArray()
        val copy = folder.newFile("copy").apply { writeBytes(bytes) }
        val target = Uri.parse("content://campuslife.test/documents/saved")
        val written = ByteArrayOutputStream()
        shadowOf(resolver).registerOutputStream(target, written)

        DocumentWriter(resolver).write(copy, target)

        assertArrayEquals(bytes, written.toByteArray())
    }
}
