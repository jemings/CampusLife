package campuslife.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R

/** "데이터 복원" over "데이터 백업" (D60). */
@Composable
fun RestoreScreen(model: RestoreModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val state by model.state.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    LifecycleResumeEffect(model) {
        model.front(true)
        onPauseOrDispose { model.front(false) }
    }
    val onPress = { press: Press ->
        when (press) {
            Press.Restoring.TO_BACKUP -> onBack()
            is Press.Restoring -> press.does(model)
            is Press.Restore -> model.restore(press.stored)
            is Press.BringBack -> model.bringBack(press.to)
            else -> error("no press of this screen: $press")
        }
    }
    LazyColumn(
        modifier.fillMaxSize().testTag(RESTORE_LIST),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item("back") { TextButton(onBack) { Text(stringResource(R.string.restore_to_backup_back)) } }
        item("title") { Title(R.string.restore_title) }
        items(partsOf(state), key = ::keyOf) { PartRead(it, onPress) }
    }
    state.question?.let { Asked(it, model::confirm, model::refuse) }
}

@Composable
private fun Asked(question: RestoreState.Question, onConfirm: () -> Unit, onRefuse: () -> Unit) {
    val asking = askingOf(question)
    AppDialog(
        onRefuse,
        title = { Text(stringResource(asking.title)) },
        confirmButton = { TextButton(onConfirm) { Text(stringResource(asking.confirm)) } },
        dismissButton = { TextButton(onRefuse) { Text(stringResource(R.string.restore_ask_not)) } },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            asking.lines.forEach { Text(textOf(it)) }
        }
    }
}

const val RESTORE_LIST = "restore-list"
