package campuslife.android.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.File
import java.io.IOException

/** An export's ends at the document the system's "save as" made (#76 decision 6). */
class DocumentWriter(private val resolver: ContentResolver) {
    /** Writes [from] whole over [to]; throws IOException, or what the provider throws, when it cannot. */
    fun write(from: File, to: Uri) {
        val out = resolver.openOutputStream(to, "wt") ?: throw IOException("no stream for $to")
        out.use { sink -> from.inputStream().use { it.copyTo(sink) } }
    }

    /**
     * Deletes [to], which the picker made before anything whole was written to it (API 19). A provider that cannot
     * leaves it, logged: the user sees the export was not saved either way.
     */
    fun discard(to: Uri) {
        try {
            DocumentsContract.deleteDocument(resolver, to)
        } catch (left: Exception) {
            Log.w(TAG, "a document an export began was not deleted", left)
        }
    }

    private companion object {
        const val TAG = "DocumentWriter"
    }
}
