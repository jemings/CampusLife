package campuslife.android.alarm

import campuslife.android.data.UserData
import campuslife.wire.Agenda
import campuslife.wire.CourseFields
import campuslife.wire.InstantSerializer
import campuslife.wire.ItemKind
import campuslife.wire.LocalTimeRule
import campuslife.wire.occurrences
import campuslife.wire.wireJson
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** The pre-class alarm, a device-local setting and no contract field, so an iPad does not ring as well (decision 9). */
data class ClassAlarms(val enabled: Boolean = true, val leadMinutes: Int = DEFAULT_LEAD_MINUTES) {
    init {
        require(leadMinutes in 0..MAX_LEAD_MINUTES) { "a lead of $leadMinutes minutes" }
    }

    companion object {
        const val DEFAULT_LEAD_MINUTES = 10
        const val MAX_LEAD_MINUTES = 120
    }
}

enum class AlarmKind { CLASS, REMINDER }

/** One local notification at [at]; [key] names it across plans, so a plan replaces the one before it. */
data class Alarm(
    val key: String,
    val at: Instant,
    val kind: AlarmKind,
    val itemId: String,
    val title: String,
    /** A class's start; null for a reminder. */
    val startsAt: Instant? = null,
    /** A class's room. */
    val detail: String? = null,
)

/** Which alarms the Items shown ask for (decision 9, D19): the soonest [MAX_ALARMS] within [HORIZON] after now. */
object AlarmPlanner {
    val HORIZON: Duration = Duration.ofDays(8)
    const val MAX_ALARMS = 100

    /** The Item an [Alarm.key] is of. */
    fun itemOf(key: String): String? = key.split(':').getOrNull(1)

    fun plan(items: List<UserData.ItemView>, classAlarms: ClassAlarms, now: Instant): List<Alarm> {
        val until = now + HORIZON
        val lead = Duration.ofMinutes(classAlarms.leadMinutes.toLong())
        val beforeClass = if (classAlarms.enabled) items.flatMap { classes(it, lead, now, until) } else emptyList()
        return (beforeClass + items.flatMap { reminders(it, now, until) })
            .distinctBy { it.key }
            .sortedBy { it.at }
            .take(MAX_ALARMS)
    }

    /** The meetings of a course's slots whose alarm, [lead] before, falls after [now] and by [until]. */
    private fun classes(item: UserData.ItemView, lead: Duration, now: Instant, until: Instant): List<Alarm> {
        if (item.kind != ItemKind.COURSE) return emptyList()
        val fields = runCatching { item.typedFields() as CourseFields }.getOrNull() ?: return emptyList()
        return fields.scheduleSlots.orEmpty().flatMap { slot -> meetings(slot, now, until + lead) }
            .map { it.start }
            .filter { it - lead > now && it - lead <= until }
            .map { start ->
                Alarm("class:${item.id}:${start.toEpochMilli()}", start - lead, AlarmKind.CLASS, item.id, item.title, start, fields.room)
            }
    }

    /** A slot's meetings starting from [from] to [until], walking only the days of the slot's zone between them. */
    private fun meetings(slot: LocalTimeRule, from: Instant, until: Instant) = runCatching {
        val zone = ZoneId.of(slot.tz)
        slot.occurrences(from.atZone(zone).toLocalDate().minusDays(1), until.atZone(zone).toLocalDate().plusDays(1))
    }.getOrDefault(emptyList())

    /**
     * fields.reminders of any kind (decision 9): each instant after [now] and by [until]; none of a done Item, whose
     * reminders are kept for when it is not done again (#117 decision 1).
     */
    private fun reminders(item: UserData.ItemView, now: Instant, until: Instant): List<Alarm> {
        val fields = item.row[FIELDS] as? JsonObject
        if (Agenda.isDone(fields)) return emptyList()
        val listed = (fields?.get(REMINDERS) as? JsonArray).orEmpty()
        return listed.mapNotNull { runCatching { wireJson.decodeFromJsonElement(InstantSerializer, it) }.getOrNull() }
            .filter { it > now && it <= until }
            .map { at -> Alarm("reminder:${item.id}:${at.toEpochMilli()}", at, AlarmKind.REMINDER, item.id, item.title) }
    }

    private const val FIELDS = "fields"
    private const val REMINDERS = "reminders"
}
