package campuslife.android.alarm

import android.content.SharedPreferences

/** The pre-class alarm setting, kept on this device only. */
class AlarmSettings(private val prefs: SharedPreferences) {
    fun classAlarms(): ClassAlarms = ClassAlarms()

    fun setClassAlarms(value: ClassAlarms) {}
}
