package campuslife.android.alarm

import android.content.SharedPreferences

/** The pre-class alarm setting, kept on this device only. A lead out of range reads as the default. */
class AlarmSettings(private val prefs: SharedPreferences) {
    fun classAlarms(): ClassAlarms {
        val lead = prefs.getInt(LEAD_MINUTES, ClassAlarms.DEFAULT_LEAD_MINUTES)
        return ClassAlarms(
            enabled = prefs.getBoolean(ENABLED, true),
            leadMinutes = lead.takeIf { it in 0..ClassAlarms.MAX_LEAD_MINUTES } ?: ClassAlarms.DEFAULT_LEAD_MINUTES,
        )
    }

    fun setClassAlarms(value: ClassAlarms) {
        prefs.edit().putBoolean(ENABLED, value.enabled).putInt(LEAD_MINUTES, value.leadMinutes).apply()
    }

    companion object {
        const val ENABLED = "class_alarm_enabled"
        const val LEAD_MINUTES = "class_alarm_lead_minutes"
    }
}
