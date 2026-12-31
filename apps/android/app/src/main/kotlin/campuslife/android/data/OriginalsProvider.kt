package campuslife.android.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import campuslife.android.AppGraph
import java.io.File
import java.io.FileNotFoundException

/**
 * What another app reads an original through (#311): the one it was handed ([viewing]) and no other, as the system lets it ask for
 * that address alone, and only to read. It answers for the files of [BlobFiles] and nothing else of the app's.
 */
class OriginalsProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = partsOf(uri).type

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val asked = partsOf(uri)
        val told = mapOf<String, Any>(OpenableColumns.DISPLAY_NAME to asked.name, OpenableColumns.SIZE to fileOf(asked).length())
        val columns = (projection?.toList() ?: told.keys.toList()).filter(told::containsKey)
        return MatrixCursor(columns.toTypedArray()).apply { addRow(columns.map(told::get)) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("an original is only read")
        return ParcelFileDescriptor.open(fileOf(partsOf(uri)), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("an original is only read")

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("an original is only read")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("an original is only read")

    private class Parts(val sha256: String, val type: String, val name: String)

    private fun partsOf(uri: Uri): Parts {
        val parts = uri.pathSegments
        if (parts.size != 3 || !isSha256(parts[0])) throw FileNotFoundException("no original is at $uri")
        return Parts(parts[0], parts[1], parts[2])
    }

    private fun fileOf(asked: Parts): File =
        BlobFiles(File(context!!.filesDir, AppGraph.BLOBS)).file(asked.sha256).takeIf { it.isFile } ?: throw FileNotFoundException("the original ${asked.sha256} is not here")

    companion object {
        /**
         * Asks for an app that shows the original [sha256], called [name], as [type]; that app may read it until it closes it. The name
         * came from another app, and one that makes a file by it must make it where it means to.
         */
        fun viewing(context: Context, sha256: String, name: String, type: String): Intent {
            val at = Uri.Builder().scheme("content").authority("${context.packageName}.originals").appendPath(sha256).appendPath(type).appendPath(plain(name)).build()
            return Intent(Intent.ACTION_VIEW).setDataAndType(at, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        /** [name] as that of one file: it leads to no folder, and nothing in it is not to be seen. */
        private fun plain(name: String): String =
            name.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("").takeUnless { it in NO_FILE } ?: "_"

        private val NO_FILE = setOf("", ".", "..")
    }
}
