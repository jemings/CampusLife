package campuslife.android.backup

import android.content.Context
import android.os.Build
import android.provider.Settings

/** What the user calls this phone, which a backup says so that one can be told from another's. */
fun deviceName(context: Context): String =
    oneLine(Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME).orEmpty()) ?: oneLine(Build.MODEL.orEmpty()) ?: "Android"

/** [said] as a backup takes it: one line of at most 64 code points. Null when nothing is left. */
internal fun oneLine(said: String): String? {
    val line = said.map { if (it.isISOControl() || it.isWhitespace() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069') ' ' else it }.joinToString("").trim()
    val paired = line.filterIndexed { at, unit ->
        !unit.isSurrogate() || unit.isHighSurrogate() && line.getOrNull(at + 1)?.isLowSurrogate() == true || unit.isLowSurrogate() && line.getOrNull(at - 1)?.isHighSurrogate() == true
    }
    return paired.codePoints().limit(64).toArray().let { String(it, 0, it.size) }.trim().ifEmpty { null }
}
