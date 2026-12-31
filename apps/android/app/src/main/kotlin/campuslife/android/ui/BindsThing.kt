package campuslife.android.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.LectureList
import campuslife.android.lectures.Thing

/** The button that binds [thing], which the list calls [name], now of the lectures [of], to another, or to none. */
@Composable
internal fun BindsThing(thing: Thing, name: String, of: List<Lecture>, model: BindingModel) {
    val state by model.state.collectAsStateWithLifecycle()
    var choosing by rememberSaveable(thing.id) { mutableStateOf(false) }
    val named = stringResource(if (of.isEmpty()) R.string.bind_named else R.string.bind_change_named, name)
    OutlinedButton({ choosing = true }, Modifier.semantics { contentDescription = named }, !state.writing) {
        Text(stringResource(if (of.isEmpty()) R.string.bind else R.string.bind_change))
    }
    if (!choosing) return
    val lectures by model.lectures.collectAsStateWithLifecycle()
    LectureChoice(lectures, of, { choosing = false }) { to ->
        choosing = false
        model.bind(thing, to)
    }
}

/** The lectures there are, the ones it is [of] marked, and none, for a press on one to choose it. */
@Composable
private fun LectureChoice(lectures: LectureList?, of: List<Lecture>, onClose: () -> Unit, onPick: (Lecture?) -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(stringResource(R.string.bind_which)) },
    text = {
        val ids = of.map { it.id }
        when {
            lectures == null -> Text(stringResource(R.string.agenda_loading))
            lectures.courses.isEmpty() && of.isEmpty() -> Text(stringResource(R.string.bind_no_lectures))
            else -> LazyColumn {
                item(key = "none") { Choice(stringResource(R.string.bind_none), of.isEmpty()) { onPick(null) } }
                for (course in lectures.courses) {
                    item(key = "course:${course.id}") { LectureHeading(course.title ?: stringResource(R.string.lectures_no_course)) }
                    items(course.lectures, key = { it.id }) { Choice("${it.title}\n${dateOf(it)}", it.id in ids) { onPick(it) } }
                }
            }
        }
    },
    confirmButton = { TextButton(onClose) { Text(stringResource(R.string.materials_cancel)) } },
)

@Composable
private fun Choice(text: String, chosen: Boolean, onPick: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(chosen, role = Role.RadioButton, onClick = onPick),
    verticalAlignment = Alignment.CenterVertically,
) {
    RadioButton(chosen, onClick = null)
    Text(text)
}

/** What the last press on [BindsThing] led to; null while there is nothing to say. */
@Composable
internal fun boundLine(model: BindingModel, modifier: Modifier = Modifier): StatusLine? {
    val state by model.state.collectAsStateWithLifecycle()
    val undo = state.undo
    val told = state.told
    return when {
        told != null -> StatusLine("bound:$told") {
            val text = stringResource(if (told == BindingModel.Told.NOT_BOUND) R.string.bind_not_stored else R.string.bind_not_taken_back)
            ToldLine(text, stringResource(R.string.bind_line_named), model::dismissTold, modifier)
        }
        undo != null -> StatusLine("bound:${undo.until}") {
            Row(modifier, verticalAlignment = Alignment.CenterVertically) {
                Text(undo.to?.let { stringResource(R.string.bind_done, it.title) } ?: stringResource(R.string.bind_loosened), Modifier.weight(1f))
                TextButton(model::undo, enabled = !state.writing) { Text(stringResource(R.string.agenda_undo)) }
            }
        }
        else -> null
    }
}
