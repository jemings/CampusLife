package campuslife.android.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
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

    @Test
    fun `a document an export could not fill is deleted through its provider`() {
        DeletingProvider.asked.clear()
        Robolectric.setupContentProvider(DeletingProvider::class.java, "campuslife.test.deleting")

        DocumentWriter(resolver).discard(Uri.parse("content://campuslife.test.deleting/documents/saved"))

        assertEquals(listOf("android:deleteDocument"), DeletingProvider.asked)
    }

    @Test
    fun `a provider that cannot delete leaves the export to say it was not saved, not to crash`() {
        DocumentWriter(resolver).discard(Uri.parse("content://campuslife.test.nobody/documents/saved"))
    }
}

/** A documents provider that only notes the calls made to it, as `DocumentsContract` makes them. */
class DeletingProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        asked += method
        return Bundle()
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0

    companion object {
        val asked = mutableListOf<String>()
    }
}
