package campuslife.android.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.icu.lang.UCharacter
import android.icu.lang.UProperty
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

        /**
         * [name] as that of one file: it leads to no folder, and reads as it is, with nothing in it that is not seen or that turns
         * the direction of what is. What joins two letters or emoji stays, and what says how an emoji looks.
         */
        private fun plain(name: String): String {
            val points = name.codePoints().toArray()
            return buildString {
                for ((at, point) in points.withIndex()) if (isPlain(point) || joins(points, at)) appendCodePoint(point) else append('_')
            }.takeUnless { it in NO_FILE } ?: "_"
        }

        private fun isPlain(point: Int): Boolean =
            point != '/'.code && point != '\\'.code && point != BLANK_BRAILLE && Character.getType(point) !in UNSEEN &&
                !UCharacter.hasBinaryProperty(point, UProperty.DEFAULT_IGNORABLE_CODE_POINT)

        private fun joins(points: IntArray, at: Int): Boolean = when (points[at]) {
            JOINER, NON_JOINER -> at + 1 < points.size && isJoined(points[at + 1]) && beforeMarks(points, at)?.let(::isJoined) == true
            in LOOKS_OF_EMOJI -> at > 0 && (isEmoji(points[at - 1]) || points.getOrNull(at + 1) == KEYCAP)
            else -> false
        }

        /** The letter or the emoji the one at [at] comes after, whatever marks stand between; null for none. */
        private fun beforeMarks(points: IntArray, at: Int): Int? =
            points.take(at).lastOrNull { it !in LOOKS_OF_EMOJI && Character.getType(it) !in MARKS }

        private fun isJoined(point: Int): Boolean = (Character.isLetter(point) || isEmoji(point)) && isPlain(point)

        /** Not by [UProperty.EMOJI], which the digits have. */
        private fun isEmoji(point: Int): Boolean =
            UCharacter.hasBinaryProperty(point, UProperty.EXTENDED_PICTOGRAPHIC) || UCharacter.hasBinaryProperty(point, UProperty.EMOJI_PRESENTATION)

        private const val JOINER = 0x200D
        private const val NON_JOINER = 0x200C
        private const val KEYCAP = 0x20E3
        private val LOOKS_OF_EMOJI = 0xFE0E..0xFE0F

        /** A symbol by its class, and empty. */
        private const val BLANK_BRAILLE = 0x2800
        private val UNSEEN = setOf(Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE)
            .mapTo(HashSet()) { it.toInt() }
        private val MARKS = setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK).mapTo(HashSet()) { it.toInt() }

        private val NO_FILE = setOf("", ".", "..")
    }
}
