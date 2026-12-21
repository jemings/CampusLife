package campuslife.android.ui

import campuslife.android.agenda.ItemEdits
import campuslife.android.data.UserData
import campuslife.wire.Progress
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The Item screen's edits (#117 decisions 6, 9); stubbed until PR3's code lands. */
@Suppress("UNUSED_PARAMETER")
class ItemEditor(private val data: UserData, private val scope: CoroutineScope) {
    data class DueDraft(val itemId: String, val date: String, val time: String, val moveReminders: Boolean)

    data class ReminderDraft(val itemId: String, val date: String, val time: String)

    data class Refused(val itemId: String, val why: ItemEdits.Refusal)

    val due: StateFlow<DueDraft?> = MutableStateFlow(null)
    val reminder: StateFlow<ReminderDraft?> = MutableStateFlow(null)
    val refusal: StateFlow<Refused?> = MutableStateFlow(null)

    fun setProgress(view: UserData.ItemView, to: Progress?): Unit = TODO("#117 PR3")

    fun typeReminder(itemId: String, date: String, time: String): Unit = TODO("#117 PR3")

    fun addReminder(view: UserData.ItemView): Unit = TODO("#117 PR3")

    fun removeReminder(view: UserData.ItemView, at: Instant): Unit = TODO("#117 PR3")

    fun startDue(view: UserData.ItemView): Unit = TODO("#117 PR3")

    fun typeDue(date: String, time: String): Unit = TODO("#117 PR3")

    fun moveRemindersWithDue(move: Boolean): Unit = TODO("#117 PR3")

    fun cancelDue(): Unit = TODO("#117 PR3")

    fun plan(view: UserData.ItemView): ItemEdits.DueMove? = TODO("#117 PR3")

    fun saveDue(view: UserData.ItemView): Unit = TODO("#117 PR3")
}
