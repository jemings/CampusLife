package campuslife.android.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import java.io.File
import java.io.FileNotFoundException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** What of the app's files another app reads: the one original it was handed, and nothing beside (#311). */
@RunWith(AndroidJUnit4::class)
class OriginalsProviderTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val resolver = context.contentResolver
    private val blobs = File(context.filesDir, AppGraph.BLOBS)
    private val original = File(blobs, BLOB)
    private val at: Uri get() = OriginalsProvider.viewing(context, BLOB, "1주차/강의 ../안.pptx", PPTX).data!!

    @Before
    fun put() {
        blobs.mkdirs()
        original.writeText("발표 자료")
    }

    @After
    fun clear() {
        blobs.deleteRecursively()
    }

    private fun read(uri: Uri): ByteArray = resolver.openInputStream(uri)!!.use { it.readBytes() }

    @Test
    fun `the original goes out under its name and type, and is asked for to be read alone`() {
        val asked = OriginalsProvider.viewing(context, BLOB, "1주차/강의 ../안.pptx", PPTX)

        assertEquals(Intent.ACTION_VIEW to PPTX, asked.action to asked.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, asked.flags)
        assertEquals(PPTX, resolver.getType(at))
        assertArrayEquals("발표 자료".toByteArray(), read(at))
        resolver.query(at, null, null, null, null)!!.use { told ->
            told.moveToFirst()
            assertEquals("1주차_강의 .._안.pptx", told.getString(told.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals("발표 자료".toByteArray().size.toLong(), told.getLong(told.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
    }

    /** An app that makes a file of that name would make it elsewhere than it means to. */
    @Test
    fun `the name that goes out is of one file and of nothing beside, and keeps its ending`() {
        val names = mapOf(
            "과제 1.hwp" to "과제 1.hwp",
            "../../data/강의.pdf" to ".._.._data_강의.pdf",
            "C:\\강의\\안.pptx" to "C:_강의_안.pptx",
            "첫\n줄\u0000\u007f.txt" to "첫_줄__.txt",
            "." to "_",
            ".." to "_",
            "" to "_",
            "강의\u202Efdp.apk" to "강의_fdp.apk",
            "\u2066안\u2069\u200F.pdf" to "_안__.pdf",
            "안\u200B\uFEFF\u2060\u00AD.pdf" to "안____.pdf",
            "안\uFFF9녕\uFFFB.pdf" to "안_녕_.pdf",
            "첫\u2028둘\u2029.txt" to "첫_둘_.txt",
            // Letters by their class, and nothing to the eye.
            "안\u3164\u115F\uFFA0.pdf" to "안___.pdf",
            "안\u2800\u034F\uDB40\uDC41.pdf" to "안___.pdf",
            "안\uD83D.pdf" to "안_.pdf",
            // What joins letters, as in Persian and Hindi, and emoji.
            "می\u200Cخواهم.pdf" to "می\u200Cخواهم.pdf",
            "क्\u200Dष.pdf" to "क्\u200Dष.pdf",
            "👩\u200D💻 ❤\uFE0F\u200D🔥 👩🏽\u200D🚀.pdf" to "👩\u200D💻 ❤\uFE0F\u200D🔥 👩🏽\u200D🚀.pdf",
            "\u200D안\u200D.pdf" to "_안_.pdf",
            "1\u200C2 안\u200D\u200D나.pdf" to "1_2 안__나.pdf",
            "1\uFE0F\u20E3주차.pdf" to "1\uFE0F\u20E3주차.pdf",
            "안\uFE0F.pdf" to "안_.pdf",
        )

        for ((name, told) in names) {
            val at = OriginalsProvider.viewing(context, BLOB, name, PPTX).data!!
            assertEquals(told, resolver.query(at, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)!!.use { it.moveToFirst(); it.getString(0) })
            assertArrayEquals("발표 자료".toByteArray(), read(at))
        }
    }

    @Test
    fun `nothing changes an original through it`() {
        for (mode in listOf("w", "wa", "wt", "rw", "rwt")) {
            assertThrows(mode, SecurityException::class.java) { resolver.openFileDescriptor(at, mode) }
        }
        assertThrows(UnsupportedOperationException::class.java) { resolver.delete(at, null, null) }
        assertThrows(UnsupportedOperationException::class.java) { resolver.update(at, ContentValues(), null, null) }
        assertThrows(UnsupportedOperationException::class.java) { resolver.insert(at, ContentValues()) }
        assertEquals("발표 자료", original.readText())
    }

    @Test
    fun `no other file of the app is read through it, and no list of them`() {
        File(context.filesDir, "store").mkdirs()
        File(context.filesDir, "store/campuslife.db").writeText("원장")
        File(blobs, "$BLOB.part").writeText("쓰다 만 것")
        val root = Uri.parse("content://${context.packageName}.originals")

        for (path in listOf("../store/campuslife.db", "store", "$BLOB.part", "..", "", BLOB.uppercase(), "0".repeat(64))) {
            val asked = root.buildUpon().appendPath(path).appendPath(PPTX).appendPath("이름").build()
            assertThrows(path, FileNotFoundException::class.java) { read(asked) }
        }
        for (asked in listOf(root, Uri.withAppendedPath(root, BLOB), Uri.parse("$at/more"))) {
            assertThrows("$asked", FileNotFoundException::class.java) { read(asked) }
        }
    }

    @Test
    fun `the manifest lets no app ask a provider unasked`() {
        val providers = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS).providers.orEmpty()
        val own = providers.single { it.name == OriginalsProvider::class.java.name }

        assertFalse(providers.filter { it.exported }.joinToString { it.name }, providers.any { it.exported })
        assertEquals(listOf(own.name), providers.filter { it.grantUriPermissions }.map { it.name })
        assertEquals("${context.packageName}.originals", own.authority)
        assertTrue(own.uriPermissionPatterns.isNullOrEmpty())
    }

    private companion object {
        val BLOB = "5a".repeat(32)
        const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    }
}
