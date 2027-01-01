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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.android.search.Hit
import campuslife.wire.ItemKind
import kotlinx.coroutines.flow.StateFlow

/** Where each thing the search finds lives: the models that show it on its own destination show it here too. */
class SearchPlaces(
    private val agenda: AgendaModel,
    private val lectures: LecturesModel,
    private val stock: StockModel,
    private val binding: BindingModel,
    private val onThrowAway: (itemId: String, title: String) -> Unit,
    private val onMakeCard: (Lecture) -> Unit,
    private val waitingCards: StateFlow<Map<String?, ItemCreator.Form>>,
) {
    fun open(hit: Hit) {
        when {
            hit.isLecture -> lectures.open(Lecture(hit.id, hit.title, hit.day, courseId = null))
            hit.what == Hit.What.ITEM -> agenda.open(hit.id)
            // A file or words open as the screen reads the rows that have them.
            else -> Unit
        }
    }

    /** [hit] of [search], each from its own state. */
    @Composable
    fun Detail(layout: AppLayout, hit: Hit, search: SearchModel) {
        key(hit.key) {
            when {
                hit.isLecture -> LectureFound(layout, search)
                hit.what == Hit.What.ITEM -> ItemFound(search)
                else -> TakenFound(hit, search)
            }
        }
    }

    private val Hit.isLecture: Boolean get() = kind == ItemKind.LECTURE_SESSION

    @Composable
    private fun ItemFound(search: SearchModel) = AgendaDetail(
        agenda,
        onClose = {
            agenda.close()
            // What was closed may have been the form over the Item.
            if (agenda.openItem.value == null && agenda.creator.form.value == null) search.close()
        },
        onThrowAway = { onThrowAway(it.id, it.title) },
    )

    @Composable
    private fun LectureFound(layout: AppLayout, search: SearchModel) {
        val open by lectures.open.collectAsStateWithLifecycle()
        LeftBehind(open != null, search)
        LecturesScreen(
            // The pane is one of the search's two: there is no room in it for two of its own.
            layout.copy(twoPanes = false),
            lectures,
            binding = binding,
            onThrowAway = { onThrowAway(it.id, it.title) },
            cardsOf = CardsOfLecture(onMakeCard, { search.open(Hit.keyOf(Hit.What.ITEM, it)); agenda.open(it) }, waitingCards),
        )
    }

    /** Closes what is open of the search once it was [here] and is not: the screen that showed it was left. */
    @Composable
    private fun LeftBehind(here: Boolean, search: SearchModel) {
        // Not saved: a process made anew is not here yet as it opens again what was left open.
        var was by remember { mutableStateOf(false) }
        LaunchedEffect(here) {
            if (here) was = true else if (was) search.close()
        }
    }

    /** A file, a shared text, or what a Capture says itself, as "자료" has it. */
    @Composable
    private fun TakenFound(hit: Hit, search: SearchModel) {
        val taken by stock.stock.collectAsStateWithLifecycle()
        val thing = taken?.find(hit)
        val open by stock.open.collectAsStateWithLifecycle()
        val session by stock.evidence.material.collectAsStateWithLifecycle()
        var viewed by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(thing?.id) {
            if (viewed || thing !is Thing.File || thing.opens == null) return@LaunchedEffect
            viewed = true
            stock.evidence.view(thing.entry)
        }
        val isOpen = thing != null && open != null && session?.let { thing.isOpen(it.subject.key) } == true
        LeftBehind(isOpen, search)
        MaterialExport(stock.evidence, session)
        val shown = session
        if (isOpen && shown != null) {
            val removed by stock.evidence.removed.collectAsStateWithLifecycle()
            EvidencePane(shown, open, taken, stock.evidence, PlatformViewer, if (removed) stringResource(R.string.materials_removed) else null)
            return
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = search::close) { Text(stringResource(R.string.search_back)) }
            val refused by stock.evidence.refused.collectAsStateWithLifecycle()
            refused?.let { Text(stringResource(whyOf(it, onLecture = false))) }
            boundLine(binding)?.content?.invoke()
            when (thing) {
                null -> Text(stringResource(R.string.search_reading))
                is Thing.Words -> WordsFound(thing)
                else -> ThingRow(thing, stock.evidence.onThing(binding), session, of = taken?.lecturesOf(thing).orEmpty(), tells = true)
            }
        }
    }

    @Composable
    private fun WordsFound(thing: Thing.Words) {
        val name = titleOf(thing)
        Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Words(thing.text)
        // A tie of their whole Capture would hold its files too (ThingRow).
        if (!thing.hasFiles) BindsThing(thing, name, stock.stock.collectAsStateWithLifecycle().value?.lecturesOf(thing).orEmpty(), binding)
        DeletesThing(thing, name)
    }

    private fun Stock.find(hit: Hit): Thing? = things.firstOrNull {
        when (hit.what) {
            Hit.What.FILE, Hit.What.SHARED -> it is Thing.File && it.id == hit.id
            else -> it is Thing.Words && it.capture == hit.id
        }
    }
}
