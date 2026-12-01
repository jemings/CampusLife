package campuslife.android.campus

import campuslife.android.data.UserData
import campuslife.wire.CourseFields
import campuslife.wire.LocalDay
import campuslife.wire.TermFields
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Terms, courses and the LectureSession of a course on a day, over the write seam [UserData]. A value the Hub's
 * contract refuses is refused here with an IllegalArgumentException, so it never waits in the Outbox to be rejected.
 */
class Campus(private val data: UserData) {
    data class Term(val id: String, val title: String, val fields: TermFields, val pending: Boolean)

    data class Course(val id: String, val title: String, val fields: CourseFields, val pending: Boolean)

    /** Terms latest first, courses by title. */
    data class Timetable(val terms: List<Term>, val courses: List<Course>)

    fun observe(): Flow<Timetable> = emptyFlow()

    fun addTerm(title: String, fields: TermFields): String = TODO()

    /** Sets the term to [title] and [fields]; members of the fields this build does not know stay as they are. */
    fun editTerm(id: String, title: String, fields: TermFields): Unit = TODO()

    fun addCourse(title: String, fields: CourseFields): String = TODO()

    /** Sets the course to [title] and [fields]; members of the fields this build does not know stay as they are. */
    fun editCourse(id: String, title: String, fields: CourseFields): Unit = TODO()

    /** Deletes a term or a course. */
    fun remove(id: String): Unit = TODO()

    /** The LectureSession of the course on [day]: the one shown for that date, or a new one (D10). */
    fun sessionFor(courseId: String, day: LocalDay): String = TODO()
}
