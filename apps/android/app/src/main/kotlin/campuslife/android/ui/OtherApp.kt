package campuslife.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import campuslife.android.R
import campuslife.android.data.MaterialShelf
import campuslife.android.data.OriginalsProvider
import campuslife.android.data.shownName
import campuslife.android.ui.MaterialsModel.Subject

/** An original as it leaves the app: its bytes [blob], what it is called, and the [types] an app may know it as, the likeliest first. */
data class Original(val blob: String, val name: String?, val types: List<String>) {
    companion object {
        fun of(entry: MaterialShelf.Entry): Original =
            entry.attachment.run { Original(blobSha256, shownName, typesOf(detectedMime, declaredMime)) }

        fun of(subject: Subject): Original = when (subject) {
            is Subject.Shelved -> of(subject.entry)
            is Subject.Cited -> Original(subject.blob, subject.name, typesOf(subject.mediaType, null))
        }

        /** Its bytes say what a file is; only of one they do not tell counts what it was [declared] as. */
        private fun typesOf(detected: String?, declared: String?): List<String> = when (detected) {
            null, OCTETS -> listOfNotNull(declared?.takeIf { it != OCTETS }, OCTETS)
            else -> listOf(detected) + ALSO[detected].orEmpty()
        }

        private const val OCTETS = "application/octet-stream"

        /** Neither has a type all apps agree on. */
        private val ALSO = mapOf(
            "application/x-hwp" to listOf("application/haansofthwp", "application/vnd.hancom.hwp"),
            "application/hwp+zip" to listOf("application/haansofthwpx", "application/vnd.hancom.hwpx"),
        )
    }
}

/** Has another app show [original], one the user picks where there are several; false when there is none for it that this app may start. */
private fun handOver(context: Context, original: Original, name: String): Boolean = original.types.any { type ->
    try {
        context.startActivity(OriginalsProvider.viewing(context, original.blob, name, type))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (refused: SecurityException) {
        Log.w("OtherApp", "an app for $type may not be started", refused)
        false
    }
}

/** The one way an original leaves for another app: by this press, to be read. That no app takes it is said under it. [title] is what the list calls it. */
@Composable
internal fun OpensElsewhere(original: Original, enabled: Boolean = true, title: String? = null) {
    val context = LocalContext.current
    val name = original.name ?: stringResource(R.string.materials_unnamed)
    val named = stringResource(R.string.other_app_named, title ?: name)
    var none by rememberSaveable(original) { mutableStateOf(false) }
    Column {
        OutlinedButton({ none = !handOver(context, original, name) }, Modifier.semantics { contentDescription = named }, enabled) {
            Text(stringResource(R.string.other_app))
        }
        if (none) Text(stringResource(R.string.other_app_none), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
    }
}
