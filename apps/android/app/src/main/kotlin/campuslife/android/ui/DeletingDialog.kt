package campuslife.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.data.Deleting
import campuslife.android.lectures.Citable
import campuslife.android.lectures.Thing
import campuslife.wire.ItemKind

/** What asks to delete a thing for good, by the name it is shown under; null where nothing is deleted. The question shows over any screen. */
val LocalDeletion = staticCompositionLocalOf<((Thing, String) -> Unit)?> { null }

/** The button that asks to delete [thing], called [name] there; of words, with the whole of the Capture they are in. */
@Composable
internal fun DeletesThing(thing: Thing, name: String, enabled: Boolean = true) {
    val ask = LocalDeletion.current ?: return
    val named = stringResource(R.string.for_good_named, name)
    TextButton(
        { ask(thing, name) },
        Modifier.semantics { contentDescription = named },
        enabled,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) { Text(stringResource(R.string.for_good)) }
}

/** The button that asks to delete the original open under [key], when it is one of [found]: a sign, as a large text leaves its title no room. */
@Composable
internal fun DeletesOpen(found: Citable?, key: String) {
    val ask = LocalDeletion.current ?: return
    val open = found?.originals?.firstOrNull { it.isOpen(key) } ?: return
    val name = found.nameOf(open)
    IconButton({ ask(open, name) }) { Icon(painterResource(R.drawable.ic_trash), stringResource(R.string.for_good_named, name)) }
}

/** The question [model] asks, over whatever screen shows. [damagedKept] and [replacedKept] when copies of an older database are kept, which nothing deletes from. */
@Composable
internal fun DeletingDialog(model: DeletingModel, damagedKept: Boolean, replacedKept: Boolean = false) {
    val state by model.state.collectAsStateWithLifecycle()
    val asked = state.asked ?: return
    val plan = asked.plan
    val isCapture = plan.whole != null
    val question = if (isCapture) R.string.deleting_ask_capture else R.string.deleting_ask
    ForGood(stringResource(question, asked.name), onClose = model::close, onConfirm = model::confirm) {
        if (asked.again) Text(stringResource(R.string.deleting_again), color = MaterialTheme.colorScheme.error)
        Text(stringResource(if (isCapture) R.string.deleting_goes_capture else R.string.deleting_goes))
        if (isCapture) Text(stringResource(R.string.deleting_whole_capture))
        if (plan.withPhotos > 0) Text(stringResource(R.string.deleting_with_photos, plan.withPhotos))
        if (plan.withFiles > 0) Text(stringResource(R.string.deleting_with_files, plan.withFiles))
        if (plan.recordings.isNotEmpty()) Text(stringResource(R.string.deleting_whole_recording))
        for (at in plan.cutRecordings) Text(stringResource(R.string.deleting_cut_recording, stringResource(R.string.lectures_recording, takenAt(at))))
        if (plan.twins > 0) Text(stringResource(R.string.deleting_twins, plan.twins))
        if (plan.alsoIn > 0) Text(stringResource(R.string.deleting_also_in, plan.alsoIn))
        if (plan.staysElsewhere > 0) Text(stringResource(R.string.deleting_stays_elsewhere, plan.staysElsewhere))
        val (held, made) = plan.made.partition { it.isHeld }
        val (holding, beside) = made.partition { it.mayHoldIt }
        val ofIt = if (isCapture) R.string.deleting_made_capture else R.string.deleting_made
        for ((items, why) in listOf(holding to ofIt, beside to R.string.deleting_made_beside)) {
            if (items.isNotEmpty()) Text(stringResource(why))
            for (item in items) Together(item, item.id in asked.together) { model.choose(item.id, it) }
        }
        if (made.any { it.kind == ItemKind.FLASHCARD && it.id in asked.together }) Text(stringResource(R.string.deleting_recalls))
        for (item in held) Text(stringResource(R.string.deleting_held, item.title))
        if (plan.photosStay > 0) Text(stringResource(R.string.deleting_photos_stay, plan.photosStay))
        if (plan.othersStay > 0) Text(stringResource(R.string.deleting_others_stay, plan.othersStay))
        for (line in recordLinesOf(plan)) Text(stringResource(line))
        Text(stringResource(R.string.deleting_copies_stay))
        if (damagedKept) Text(stringResource(R.string.for_good_damaged))
        if (replacedKept) Text(stringResource(R.string.for_good_replaced))
    }
}

/** What is left of the record of its own Capture, as [CaptureList] shows it then; nothing of one that never was, or that its other originals show. */
private fun recordLinesOf(plan: Deleting.Plan): List<Int> = listOfNotNull(
    R.string.deleting_no_sound_stays.takeIf { plan.photosStay > 0 && plan.othersStay == 0 && !plan.wordsStay },
    R.string.deleting_words_stay.takeIf { plan.wordsStay },
    R.string.deleting_record_stays.takeIf { plan.captures > 0 && plan.photosStay == 0 && plan.othersStay == 0 && !plan.wordsStay },
)

/** An Item made of the original, checked while it [goes] with it. */
@Composable
private fun Together(item: Deleting.Made, goes: Boolean, onChoose: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(goes, role = Role.Checkbox, onValueChange = onChoose), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Checkbox(goes, onCheckedChange = null)
        val kind = kindName(item.kind)
        Text("${item.title} (${if (item.isTrashed) stringResource(R.string.deleting_in_trash, kind) else kind})")
    }

/** Why the original last asked about was not deleted, or not whole; null while there is nothing to say. */
@Composable
internal fun deletingLine(model: DeletingModel): StatusLine? {
    val state by model.state.collectAsStateWithLifecycle()
    val told = state.told ?: return null
    return StatusLine("deleting:$told") {
        val text = when (told.why) {
            DeletingModel.Why.UNFINISHED -> if (told.isCapture) R.string.deleting_unfinished_capture else R.string.deleting_unfinished
            DeletingModel.Why.GONE -> if (told.isCapture) R.string.deleting_gone_capture else R.string.deleting_gone
            DeletingModel.Why.FILES_LEFT -> R.string.deleting_files_left
            DeletingModel.Why.FAILED -> if (told.isCapture) R.string.deleting_failed_capture else R.string.deleting_failed
        }
        ToldLine(stringResource(text, told.name.orEmpty()), stringResource(R.string.for_good), model::dismissTold, Modifier.padding(horizontal = 16.dp))
    }
}
