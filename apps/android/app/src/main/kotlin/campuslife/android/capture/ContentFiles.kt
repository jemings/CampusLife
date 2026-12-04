package campuslife.android.capture

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns

/**
 * Files another app hands over by content:// URI, as [Shares] takes them: the name and type the provider gives, read
 * when asked, and the bytes opened as their turn comes. Only content:// is taken: a file:// URI would read whatever path
 * it names, this app's own files too.
 */
object ContentFiles {
    fun shared(resolver: ContentResolver, uris: List<Uri>, fallbackMime: String?): List<Shares.Shared> {
        require(uris.all { it.scheme == ContentResolver.SCHEME_CONTENT }) { "only content:// files are taken" }
        return uris.map { uri ->
            Shares.Shared(
                open = { requireNotNull(resolver.openInputStream(uri)) { "the provider gave nothing for $uri" } },
                filename = name(resolver, uri),
                mime = resolver.getType(uri) ?: fallbackMime,
            )
        }
    }

    /** The name the provider shows for [uri]; null when it gives none. */
    private fun name(resolver: ContentResolver, uri: Uri): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { rows ->
            if (rows.moveToFirst() && !rows.isNull(0)) rows.getString(0) else null
        }
    } catch (_: RuntimeException) {
        // A provider that cannot answer leaves the file nameless; its bytes still come.
        null
    }
}
