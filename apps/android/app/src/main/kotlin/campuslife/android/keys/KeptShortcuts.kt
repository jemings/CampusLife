package campuslife.android.keys

import android.content.SharedPreferences

/**
 * The app's keys with the changes [prefs] holds, each under its act's name. A change is on the disk as it is told stored, all of it
 * or none. What another version of the app wrote there under a name of its own stays.
 */
fun keptShortcuts(prefs: SharedPreferences) = Shortcuts(prefs.all) { changes ->
    val edit = prefs.edit()
    for ((act, keys) in changes) if (keys == null) edit.remove(act) else edit.putString(act, keys)
    edit.commit()
}
