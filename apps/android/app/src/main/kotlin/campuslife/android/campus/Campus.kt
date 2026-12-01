package campuslife.android.campus

import campuslife.android.data.EntityRef
import campuslife.android.data.UserData
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemFields
import campuslife.wire.ItemKind
import campuslife.wire.LectureSessionFields
import campuslife.wire.LocalDay
import campuslife.wire.LocalTimeRule
import campuslife.wire.MutableEntity
import campuslife.wire.TermFields
import java.math.BigDecimal
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Terms, courses and the LectureSession of a course on a day, over the write seam [UserData]. A value the Hub's
 * contract refuses is refused here with an IllegalArgumentException, so it never waits in the Outbox to be rejected.
 */
class Campus(private val data: UserData) {
    data class Term(val id: String, val title: String, val fields: TermFields, val pending: Boolean)

    data class Course(val id: String, val title: String, val fields: CourseFields, val pending: Boolean)

    /** Terms latest first, courses by title. */
    data class Timetable(val terms: List<Term>, val courses: List<Course>)

    fun observe(): Flow<Timetable> = data.observeItems().map { items ->
        Timetable(
            terms = items.mapNotNull { item -> typed<TermFields>(item, ItemKind.TERM)?.let { Term(item.id, item.title, it, item.pending) } }
                .sortedWith(compareByDescending<Term> { it.fields.startsOn.date }.thenBy { it.title }),
            courses = items.mapNotNull { item -> typed<CourseFields>(item, ItemKind.COURSE)?.let { Course(item.id, item.title, it, item.pending) } }
                .sortedWith(compareBy<Course> { it.title }.thenBy { it.id }),
        )
    }

    fun addTerm(title: String, fields: TermFields): String {
        checkTerm(title, fields)
        return data.create(ItemData(kind = ItemKind.TERM, title = title, fields = fields.toJson()))
    }

    /** Sets the term shown as [before] to [title] and [fields]: only what differs from [before] goes out. */
    fun editTerm(before: Term, title: String, fields: TermFields) {
        checkTerm(title, fields)
        data.patch(EntityRef(MutableEntity.ITEM, before.id), changes(title, fields, TermFields.serializer()))
    }

    fun addCourse(title: String, fields: CourseFields): String {
        checkCourse(title, fields)
        return data.create(ItemData(kind = ItemKind.COURSE, title = title, fields = fields.toJson()))
    }

    /** Sets the course shown as [before] to [title] and [fields]: only what differs from [before] goes out. */
    fun editCourse(before: Course, title: String, fields: CourseFields) {
        checkCourse(title, fields)
        data.patch(EntityRef(MutableEntity.ITEM, before.id), changes(title, fields, CourseFields.serializer()))
    }

    /** Deletes a term or a course. */
    fun remove(id: String) = data.delete(EntityRef(MutableEntity.ITEM, id))

    /** The LectureSession of the course on [day]: the one shown for that date, or a new one (D10). */
    fun sessionFor(courseId: String, day: LocalDay): String {
        requireZone(day.tz)
        val course = requireNotNull(data.items().firstOrNull { it.id == courseId && it.kind == ItemKind.COURSE }) {
            "course $courseId is not shown"
        }
        val session = ItemData(
            kind = ItemKind.LECTURE_SESSION,
            title = "${course.title} ${day.date}",
            fields = LectureSessionFields(courseId, day).toJson(),
        )
        return data.findOrCreate(session) { shown ->
            typed<LectureSessionFields>(shown, ItemKind.LECTURE_SESSION)?.let { it.courseId == courseId && it.date.date == day.date } == true
        }
    }

    /** The title and each member [serializer] names, a member [fields] leaves out set to null so the patch removes it. */
    private fun <T : ItemFields> changes(title: String, fields: T, serializer: KSerializer<T>): Map<String, JsonElement> {
        val json = fields.toJson()
        val members = (0 until serializer.descriptor.elementsCount).map(serializer.descriptor::getElementName)
        return mapOf(TITLE to JsonPrimitive(title)) + members.associate { "$FIELDS_PREFIX$it" to (json[it] ?: JsonNull) }
    }

    private fun checkTerm(title: String, fields: TermFields) {
        checkTitle(title)
        require(fields.year in 1..9999) { "year ${fields.year}" }
        requireZone(fields.startsOn.tz)
        requireZone(fields.endsOn.tz)
        require(!fields.endsOn.date.isBefore(fields.startsOn.date)) { "a term ends before it starts" }
    }

    private fun checkCourse(title: String, fields: CourseFields) {
        checkTitle(title)
        require(fields.instructor?.isNotEmpty() ?: true) { "an empty instructor" }
        require(fields.room?.isNotEmpty() ?: true) { "an empty room" }
        fields.credits?.let { require(it >= BigDecimal.ZERO && it <= MAX_CREDITS) { "credits $it" } }
        fields.scheduleSlots.orEmpty().forEach(::checkSlot)
    }

    /** common/local_time_rule: rules range_order and tz_exists. */
    private fun checkSlot(slot: LocalTimeRule) {
        require(slot.weekdays.isNotEmpty() && slot.weekdays.toSet().size == slot.weekdays.size) { "weekdays ${slot.weekdays}" }
        require(slot.weekdays.all { it in 1..7 }) { "weekdays ${slot.weekdays}" }
        require(slot.end.isAfter(slot.start)) { "a slot ends before it starts" }
        require(!slot.untilDate.isBefore(slot.fromDate)) { "a slot's dates run backwards" }
        requireZone(slot.tz)
    }

    private fun checkTitle(title: String) = require(title.isNotBlank()) { "a blank title" }

    /** common/tz: an Area/Location name of the tz database. */
    private fun requireZone(tz: String) =
        require(TZ_NAME.matches(tz) && tz in ZoneId.getAvailableZoneIds()) { "$tz is not a tz database zone" }

    private inline fun <reified T : ItemFields> typed(item: UserData.ItemView, kind: ItemKind): T? =
        if (item.kind != kind) null else runCatching { item.typedFields() }.getOrNull() as? T

    private companion object {
        const val TITLE = "title"
        const val FIELDS_PREFIX = "fields."
        val MAX_CREDITS = BigDecimal(99)
        val TZ_NAME = Regex("^[A-Z][A-Za-z_]*(/[A-Za-z0-9_+-]+)+$")
    }
}
