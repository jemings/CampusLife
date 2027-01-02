package campuslife.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.android.search.Hit
import campuslife.wire.ItemKind

/**
 * The thing [hit] open in [search], as it shows on its own destination, from what [details] have open. Whatever leaves it is told to
 * [search].
 */
@Composable
fun SearchDetail(
    layout: AppLayout,
    hit: Hit,
    search: SearchModel,
    details: SearchDetails,
    agenda: AgendaModel,
    notes: NotesModel,
    binding: BindingModel,
    cardsOf: CardsOfLecture,
    onThrowAway: (itemId: String, title: String) -> Unit,
    onRestore: (itemId: String) -> Unit,
) = key(hit.key) {
    when {
        hit.kind == ItemKind.LECTURE_SESSION -> LectureFound(layout, details.lectures, search, binding, cardsOf) { onThrowAway(it.id, it.title) }
        hit.kind == ItemKind.NOTE -> NoteEditor(notes, onClose = search::back, onRestore = onRestore, onThrowAway = {
            notes.throwAway { id, title ->
                search.closeGone()
                onThrowAway(id, title)
            }
        })
        hit.what == Hit.What.ITEM -> AgendaDetail(agenda, onClose = search::back) {
            search.closeGone()
            onThrowAway(it.id, it.title)
        }
        else -> TakenFound(hit, search, details.stock, binding)
    }
}

@Composable
private fun LectureFound(layout: AppLayout, lectures: LecturesModel, search: SearchModel, binding: BindingModel, cardsOf: CardsOfLecture, onThrowAway: (Lecture) -> Unit) {
    val open by lectures.open.collectAsStateWithLifecycle()
    // One deleted is closed before the results are read without it.
    if (open == null) return Text(stringResource(R.string.search_reading), Modifier.padding(16.dp))
    LecturesScreen(
        // The pane is one of the search's two: there is no room in it for two of its own.
        layout.copy(twoPanes = false),
        lectures,
        binding = binding,
        onThrowAway = onThrowAway,
        cardsOf = cardsOf,
        onLeave = search::close,
    )
}

/** A file, a shared text, or what a Capture says itself, as "자료" has it. */
@Composable
private fun TakenFound(hit: Hit, search: SearchModel, stock: StockModel, binding: BindingModel) {
    val taken by stock.stock.collectAsStateWithLifecycle()
    val open by stock.open.collectAsStateWithLifecycle()
    val session by stock.evidence.material.collectAsStateWithLifecycle()
    val heard by stock.evidence.heard.collectAsStateWithLifecycle()
    KeepLit(heard?.playing == Playing.Sounding)
    MaterialExport(stock.evidence, session)
    val thing = taken?.find(hit)
    val shown = session
    if (thing != null && open != null && shown != null && thing.isOpen(shown.subject.key)) {
        val removed by stock.evidence.removed.collectAsStateWithLifecycle()
        EvidencePane(shown, open, taken, stock.evidence, PlatformViewer, if (removed) stringResource(R.string.materials_removed) else null, onClose = search::back)
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = search::back) { Text(stringResource(R.string.search_back)) }
        val refused by stock.evidence.refused.collectAsStateWithLifecycle()
        refused?.let { Text(stringResource(whyOf(it, onLecture = false))) }
        boundLine(binding)?.content?.invoke()
        when (thing) {
            null -> Text(stringResource(R.string.search_reading))
            is Thing.Words -> WordsFound(thing, taken?.lecturesOf(thing).orEmpty(), binding)
            else -> ThingRow(thing, stock.evidence.onThing(binding), session, of = taken?.lecturesOf(thing).orEmpty(), tells = true)
        }
    }
}

@Composable
private fun WordsFound(thing: Thing.Words, of: List<Lecture>, binding: BindingModel) {
    val name = titleOf(thing)
    Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    Words(thing.text)
    // A tie of their whole Capture would hold its files too (ThingRow).
    if (!thing.hasFiles) BindsThing(thing, name, of, binding)
    DeletesThing(thing, name)
}

private fun Stock.find(hit: Hit): Thing? = things.firstOrNull {
    when (hit.what) {
        Hit.What.FILE, Hit.What.SHARED -> it is Thing.File && it.id == hit.id
        else -> it is Thing.Words && it.capture == hit.id
    }
}
