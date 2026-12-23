package campuslife.android.campus

import campuslife.android.data.EntityRef
import campuslife.android.data.FeedRead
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
import campuslife.wire.isUuid
import java.math.BigDecimal
import java.time.LocalDate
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
    /** A term as shown; [mark] is what an edit of it begins from, with the values shown ([UserData.Drawn]). */
    data class Term(
        val id: String,
        val title: String,
        val fields: TermFields,
        val pending: Boolean,
        val mark: UserData.Mark = UserData.Mark(),
    )

    /** A course as shown, with its [mark] as a term has. */
    data class Course(
        val id: String,
        val title: String,
        val fields: CourseFields,
        val pending: Boolean,
        val mark: UserData.Mark = UserData.Mark(),
    )

    /** Terms latest first, courses by title. Whether one missing here may still come from the Hub, [read] tells. */
    data class Timetable(val terms: List<Term>, val courses: List<Course>, val read: FeedRead = FeedRead.WHOLE)

    fun observe(): Flow<Timetable> = data.observeItems().map { items ->
        Timetable(
            terms = items.mapNotNull { item -> typed<TermFields>(item, ItemKind.TERM)?.let { Term(item.id, item.title, it, item.pending, item.mark) } }
                .sortedWith(compareByDescending<Term> { it.fields.startsOn.date }.thenBy { it.title }),
            courses = items.mapNotNull(::courseOf)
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
        patch(before.id, before.mark, changes(before.title, before.fields, title, fields, TermFields.serializer()))
    }

    fun addCourse(title: String, fields: CourseFields): String {
        checkCourse(title, fields)
        return data.create(ItemData(kind = ItemKind.COURSE, title = title, fields = fields.toJson()))
    }

    /** Sets the course shown as [before] to [title] and [fields]: only what differs from [before] goes out. */
    fun editCourse(before: Course, title: String, fields: CourseFields) {
        checkCourse(title, fields)
        patch(before.id, before.mark, changes(before.title, before.fields, title, fields, CourseFields.serializer()))
    }

    /** The course shown as [id], if any. */
    fun course(id: String): Course? = data.items().firstOrNull { it.id == id }
        ?.let(::courseOf)

    private fun courseOf(item: UserData.ItemView): Course? =
        typed<CourseFields>(item, ItemKind.COURSE)?.let { Course(item.id, item.title, it, item.pending, item.mark) }

    /** Deletes a term or a course. */
    fun remove(id: String) = data.delete(EntityRef(MutableEntity.ITEM, id))

    /** The LectureSession of the course on [day]: the one shown for that date, or a new one (D10). */
    fun sessionFor(courseId: String, day: LocalDay): String {
        requireDay(day)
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

    /** A key of a patch: the value the user saw when the edit began, and the one they saved. */
    private class Change(val seen: JsonElement, val to: JsonElement)

    /**
     * Sends [changes], begun on what the user saw with [mark]: each goes over this device's own edits since, and is checked
     * at the Hub against what the user saw, not against what a pull showed since (D18, #239 decision 3).
     */
    private fun patch(id: String, mark: UserData.Mark, changes: Map<String, Change>) {
        val drawn = UserData.Drawn(changes.mapValues { it.value.seen }, if (campuslife.android.data.Mutants.on("campus-without-mark")) UserData.Mark() else mark)
        data.patch(EntityRef(MutableEntity.ITEM, id), drawn) { changes.mapValues { it.value.to } }
    }

    /**
     * The title and the members [serializer] names that differ from what was shown when the edit began (D10: a patch
     * carries only what changed). A member [fields] no longer has goes out as null, which removes it; members this
     * build does not know are in neither and stay as they are.
     */
    private fun <T : ItemFields> changes(
        titleBefore: String,
        before: T,
        title: String,
        fields: T,
        serializer: KSerializer<T>,
    ): Map<String, Change> {
        val was = before.toJson()
        val now = fields.toJson()
        val members = (0 until serializer.descriptor.elementsCount).map(serializer.descriptor::getElementName)
        val changed = members.filter { was[it] != now[it] }
            .associate { "$FIELDS_PREFIX$it" to Change(was[it] ?: JsonNull, now[it] ?: JsonNull) }
        return if (title == titleBefore) changed else changed + (TITLE to Change(JsonPrimitive(titleBefore), JsonPrimitive(title)))
    }

    private fun checkTerm(title: String, fields: TermFields) {
        checkTitle(title)
        require(fields.year in 1..9999) { "year ${fields.year}" }
        requireDay(fields.startsOn)
        requireDay(fields.endsOn)
        require(!fields.endsOn.date.isBefore(fields.startsOn.date)) { "a term ends before it starts" }
    }

    private fun checkCourse(title: String, fields: CourseFields) {
        checkTitle(title)
        require(fields.instructor?.isNotEmpty() ?: true) { "an empty instructor" }
        require(fields.room?.isNotEmpty() ?: true) { "an empty room" }
        require(fields.termId?.let(::isUuid) ?: true) { "term_id ${fields.termId}" }
        fields.credits?.let { require(it >= BigDecimal.ZERO && it <= MAX_CREDITS) { "credits $it" } }
        fields.scheduleSlots.orEmpty().forEach(::checkSlot)
    }

    /** common/local_time_rule: rules range_order and tz_exists. */
    private fun checkSlot(slot: LocalTimeRule) {
        require(slot.weekdays.isNotEmpty() && slot.weekdays.toSet().size == slot.weekdays.size) { "weekdays ${slot.weekdays}" }
        require(slot.weekdays.all { it in 1..7 }) { "weekdays ${slot.weekdays}" }
        require(slot.end.isAfter(slot.start)) { "a slot ends before it starts" }
        require(listOf(slot.start, slot.end).all { it.second == 0 && it.nano == 0 }) { "a slot's times are HH:MM" }
        requireYear(slot.fromDate)
        requireYear(slot.untilDate)
        require(!slot.untilDate.isBefore(slot.fromDate)) { "a slot's dates run backwards" }
        requireZone(slot.tz)
    }

    private fun checkTitle(title: String) = require(title.isNotBlank()) { "a blank title" }

    /** common/local_date. */
    private fun requireDay(day: LocalDay) {
        requireYear(day.date)
        requireZone(day.tz)
    }

    /** A calendar_date is written with a four-digit year, 0001 to 9999. */
    private fun requireYear(date: LocalDate) = require(date.year in 1..9999) { "the date $date" }

    /** common/tz: an Area/Location name of the tz database. */
    private fun requireZone(tz: String) =
        require(TZ_NAME.matches(tz) && tz in ZoneId.getAvailableZoneIds()) { "$tz is not a tz database zone" }

    private inline fun <reified T : ItemFields> typed(item: UserData.ItemView, kind: ItemKind): T? =
        if (item.kind != kind) null else runCatching { item.typedFields() }.getOrNull() as? T

    companion object {
        /** The zone new dates and slots take and times show in (D11). */
        const val DISPLAY_ZONE = campuslife.wire.DISPLAY_ZONE

        private const val TITLE = "title"
        private const val FIELDS_PREFIX = "fields."
        private val MAX_CREDITS = BigDecimal(99)
        private val TZ_NAME = Regex("^[A-Z][A-Za-z_]*(/[A-Za-z0-9_+-]+)+$")
    }
}
