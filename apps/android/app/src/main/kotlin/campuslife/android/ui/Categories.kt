package campuslife.android.ui

import androidx.annotation.StringRes
import campuslife.android.R
import campuslife.wire.ItemKind

/**
 * The categories a screen offers (#64 decision 10). A category is an open name (common/open_name.json): a slug the user
 * cannot type in Korean, so each example the contract lists has a name; any other slug shows, and is kept, as it is.
 */
object Categories {
    /** The examples of category in item/fields/<kind>.json, the names clients offer. */
    val EXAMPLES: Map<ItemKind, List<String>> = mapOf(
        ItemKind.ANNOUNCEMENT to listOf("academic", "administrative", "facility", "student_life"),
        ItemKind.EVENT to listOf("seminar", "festival", "special_lecture", "club_meeting"),
        ItemKind.OPPORTUNITY to listOf("scholarship", "contest", "internship", "job", "lab_recruitment"),
        ItemKind.ORGANIZATION to listOf("department", "student_council", "club", "study_group", "company"),
    )

    /** The examples of [kind], or every example once when its kind lists none or is not known, as for a patch. */
    fun choices(kind: ItemKind?): List<String> = kind?.let(EXAMPLES::get) ?: EXAMPLES.values.flatten().distinct()

    /** The name of an example; null for any other slug, which shows as it is. */
    @StringRes
    fun name(slug: String): Int? = NAMES[slug]

    private val NAMES = mapOf(
        "academic" to R.string.category_academic,
        "administrative" to R.string.category_administrative,
        "facility" to R.string.category_facility,
        "student_life" to R.string.category_student_life,
        "seminar" to R.string.category_seminar,
        "festival" to R.string.category_festival,
        "special_lecture" to R.string.category_special_lecture,
        "club_meeting" to R.string.category_club_meeting,
        "scholarship" to R.string.category_scholarship,
        "contest" to R.string.category_contest,
        "internship" to R.string.category_internship,
        "job" to R.string.category_job,
        "lab_recruitment" to R.string.category_lab_recruitment,
        "department" to R.string.category_department,
        "student_council" to R.string.category_student_council,
        "club" to R.string.category_club,
        "study_group" to R.string.category_study_group,
        "company" to R.string.category_company,
    )
}
