package campuslife.android.ui

import androidx.annotation.StringRes
import campuslife.android.R
import campuslife.wire.Cell
import campuslife.wire.EditRule
import campuslife.wire.ItemKind
import campuslife.wire.Priority
import campuslife.wire.Progress
import campuslife.wire.RejectReason

/** The names the Inbox shows for what the contract names by slug. */
internal object InboxNames {
    /** The name of a kind; null for one this build does not know, which shows as its slug. */
    @StringRes
    fun kind(kind: ItemKind): Int? = KINDS[kind]

    @StringRes
    fun cell(cell: Cell): Int = when (cell) {
        Cell.TITLE -> R.string.cell_title
        Cell.BODY -> R.string.cell_body
        Cell.STARTS_AT -> R.string.cell_starts_at
        Cell.DUE_AT -> R.string.cell_due_at
        Cell.ENDS_AT -> R.string.cell_ends_at
        Cell.ALL_DAY -> R.string.cell_all_day
        Cell.CATEGORY -> R.string.cell_category
        Cell.PLACE_TEXT -> R.string.cell_place_text
        Cell.URL -> R.string.cell_url
        Cell.DUE_TEXT -> R.string.cell_due_text
        Cell.ELIGIBILITY_TEXT -> R.string.cell_eligibility_text
        Cell.DOCUMENTS_TEXT -> R.string.cell_documents_text
        Cell.SCOPE_TEXT -> R.string.cell_scope_text
        Cell.SUBMISSION -> R.string.cell_submission
        Cell.PROGRESS -> R.string.cell_progress
        Cell.PRIORITY -> R.string.cell_priority
    }

    /** What the user is told under a cell whose value [rule] refuses. */
    @StringRes
    fun rule(rule: EditRule): Int = when (rule) {
        EditRule.URL -> R.string.rule_url
        EditRule.OPEN_NAME -> R.string.rule_open_name
        EditRule.ENDS_NEED_START -> R.string.rule_ends_need_start
        EditRule.RANGE_ORDER -> R.string.rule_range_order
        EditRule.DATES_FOLLOW_ALL_DAY -> R.string.rule_dates_follow_all_day
    }

    @StringRes
    fun reason(reason: RejectReason?): Int = when (reason) {
        null -> R.string.reason_none
        RejectReason.ID_REUSE -> R.string.reason_id_reuse
        RejectReason.NOT_CANONICAL -> R.string.reason_not_canonical
        RejectReason.OWNER -> R.string.reason_owner
        RejectReason.SCHEMA -> R.string.reason_schema
        RejectReason.DELETED -> R.string.reason_deleted
        RejectReason.LINK_TARGET_MISSING -> R.string.reason_link_target_missing
        RejectReason.UNSUPPORTED_ENTITY -> R.string.reason_unsupported_entity
    }

    @StringRes
    fun progress(progress: Progress): Int = when (progress) {
        Progress.INBOX -> R.string.progress_inbox
        Progress.PLANNED -> R.string.progress_planned
        Progress.IN_PROGRESS -> R.string.progress_in_progress
        Progress.BLOCKED -> R.string.progress_blocked
        Progress.COMPLETED -> R.string.progress_completed
        Progress.CANCELLED -> R.string.progress_cancelled
    }

    @StringRes
    fun priority(priority: Priority): Int = when (priority) {
        Priority.HIGH -> R.string.priority_high
        Priority.LOW -> R.string.priority_low
    }

    private val KINDS = mapOf(
        ItemKind.TERM to R.string.kind_term,
        ItemKind.COURSE to R.string.kind_course,
        ItemKind.LECTURE_SESSION to R.string.kind_lecture_session,
        ItemKind.ASSIGNMENT to R.string.kind_assignment,
        ItemKind.EXAM to R.string.kind_exam,
        ItemKind.TASK to R.string.kind_task,
        ItemKind.NOTE to R.string.kind_note,
        ItemKind.EVENT to R.string.kind_event,
        ItemKind.ANNOUNCEMENT to R.string.kind_announcement,
        ItemKind.OPPORTUNITY to R.string.kind_opportunity,
        ItemKind.ORGANIZATION to R.string.kind_organization,
    )
}
