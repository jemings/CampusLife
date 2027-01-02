package campuslife.android.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import campuslife.android.search.Hit
import campuslife.android.search.Looked
import campuslife.android.search.excerptsOf
import campuslife.android.search.marksIn
import campuslife.android.search.wordsOf
import campuslife.wire.Progress

const val SEARCH_FIELD = "search-field"
const val SEARCH_RESULTS = "search-results"

/**
 * The search over every destination (#311 decision 11): the words typed, what has them all, and the thing pressed as [detail]
 * shows it, over the results or beside them. Back closes the thing first, and then the search.
 */
@Composable
fun SearchScreen(layout: AppLayout, model: SearchModel, modifier: Modifier = Modifier, detail: @Composable (Hit) -> Unit) {
    val words by model.words.collectAsStateWithLifecycle()
    val found by model.found.collectAsStateWithLifecycle()
    val open by model.open.collectAsStateWithLifecycle()
    // Registered before what is open, whose own way back comes first.
    BackHandler(onBack = model::back)
    val system = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
    // Kept here, as one pane has the results go while a thing is open.
    val list = rememberLazyListState()
    TopForOtherWords(list, found?.query)
    val field = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    // Taken once: a fold must not bring the keyboard back over what is being read.
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!asked && open == null) field.requestFocus()
        asked = true
    }
    var toField by remember { mutableStateOf(false) }
    val resultsShown = layout.twoPanes || open == null
    LaunchedEffect(toField, resultsShown) {
        if (toField && resultsShown) {
            field.requestFocus()
            toField = false
        }
    }
    Does(Act.SEARCH) {
        if (!resultsShown) model.close()
        toField = true
    }
    Panes(
        layout,
        detailOpen = open != null,
        modifier,
        detailTitle = open?.let { nameOf(it) },
        list = {
            Column(Modifier.fillMaxSize()) {
                Field(words, model::type, system::onBackPressed, field) { if (found?.hits.orEmpty().isNotEmpty()) first.requestFocus() }
                Results(found, open?.key, placeIn(list, found), first) { model.open(it.key) }
            }
        },
        detail = {
            val hit = open
            if (hit == null) {
                Text(stringResource(R.string.search_none_open), Modifier.padding(16.dp))
            } else {
                detail(hit)
            }
        },
    )
}

/** Other words begin at the top of what they find; the same ones, read or shown again, do not. */
@Composable
private fun TopForOtherWords(list: LazyListState, query: String?) {
    // Their hash, as the words may be longer than a saved state keeps.
    var shownFor by rememberSaveable { mutableIntStateOf("".hashCode()) }
    LaunchedEffect(query) {
        if (query == null || query.hashCode() == shownFor) return@LaunchedEffect
        list.requestScrollToItem(0)
        shownFor = query.hashCode()
    }
}

/**
 * Where the results [found] are scrolled, [kept] but while they are read anew and are not all there: a list too short for the
 * place would lose it.
 */
@Composable
private fun placeIn(kept: LazyListState, found: SearchModel.Found?): LazyListState {
    var placedIn by remember { mutableStateOf<Int?>(null) }
    val isWhole = found != null && (!found.pending || placedIn == found.turn || kept.firstVisibleItemIndex == 0)
    if (isWhole) placedIn = found?.turn
    return if (isWhole) kept else rememberLazyListState()
}

@Composable
private fun Field(words: String, onType: (String) -> Unit, onBack: () -> Unit, focus: FocusRequester, onEnter: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(end = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.search_back)) }
        DraftField(
            words,
            onType,
            label = { Text(stringResource(R.string.search)) },
            modifier = Modifier.weight(1f).focusRequester(focus).testTag(SEARCH_FIELD),
            singleLine = true,
            trailingIcon = if (words.isEmpty()) {
                null
            } else {
                {
                    IconButton(onClick = {
                        onType("")
                        focus.requestFocus()
                    }) { Icon(painterResource(R.drawable.ic_clear), stringResource(R.string.search_clear)) }
                }
            },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onEnter() }),
        )
    }
}

@Composable
private fun Results(found: SearchModel.Found?, open: String?, state: LazyListState, first: FocusRequester, onOpen: (Hit) -> Unit) {
    val sought = remember(found?.query) { wordsOf(found?.query.orEmpty()) }
    LazyColumn(Modifier.fillMaxSize().testTag(SEARCH_RESULTS), state, contentPadding = PaddingValues(16.dp)) {
        item(key = "told") { Told(found, sought) }
        itemsIndexed(found?.hits.orEmpty(), key = { _, hit -> hit.key }) { at, hit ->
            Result(hit, sought, isOpen = hit.key == open, if (at == 0) Modifier.focusRequester(first) else Modifier) { onOpen(hit) }
        }
        if (found != null && found.hits.isNotEmpty()) item(key = "not-searched") { NotSearched() }
    }
}

/** What stands above the results, or in their place. */
@Composable
private fun Told(found: SearchModel.Found?, sought: List<String>) {
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            found == null -> Text(stringResource(R.string.search_reading))
            // Until they are read nothing can be said not to be there.
            found.pending && sought.isNotEmpty() && found.hits.isEmpty() -> Text(stringResource(R.string.search_reading_shared))
            sought.isEmpty() -> {
                Text(stringResource(R.string.search_what))
                NotSearched()
            }
            found.hits.isEmpty() -> {
                Text(stringResource(R.string.search_none), style = MaterialTheme.typography.titleMedium)
                Text(lookedThrough(found.looked))
                NotSearched()
            }
            else -> {
                Text(stringResource(R.string.search_count, found.hits.size), style = MaterialTheme.typography.bodySmall)
                if (found.pending) Text(stringResource(R.string.search_reading_shared), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun lookedThrough(looked: Looked): String = stringResource(R.string.search_looked, looked.items, looked.files, looked.words, looked.shared)

@Composable
private fun NotSearched() = Text(stringResource(R.string.search_not_searched), style = MaterialTheme.typography.bodySmall)

@Composable
private fun Result(hit: Hit, words: List<String>, isOpen: Boolean, modifier: Modifier, onOpen: () -> Unit) {
    val excerpts = remember(hit, words) { excerptsOf(hit, words) }
    val shown = if (isOpen) {
        Modifier.background(MaterialTheme.colorScheme.secondaryContainer).semantics { selected = true }
    } else {
        Modifier
    }
    Column(modifier.fillMaxWidth().then(shown).clickable(onClick = onOpen).heightIn(min = 48.dp).padding(vertical = 8.dp)) {
        if (hit.title.isNotEmpty()) {
            Text(remember(hit, words) { marked(hit.title, marksIn(hit.title, words)) }, style = MaterialTheme.typography.bodyLarge)
        }
        Text(aboutOf(hit), style = MaterialTheme.typography.bodySmall)
        for (excerpt in excerpts) {
            Text(
                marked(excerpt.text, excerpt.found),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

private fun marked(text: String, found: List<IntRange>): AnnotatedString = buildAnnotatedString {
    append(text)
    for (range in found) addStyle(SpanStyle(fontWeight = FontWeight.Bold), range.first, range.last + 1)
}

/** What [hit] is, its course, its day and whether it is done. */
@Composable
internal fun aboutOf(hit: Hit): String = listOfNotNull(
    sortOf(hit),
    hit.course,
    hit.day?.toString(),
    hit.progress?.takeIf { it in ENDED }?.let { stringResource(InboxNames.progress(it)) },
).joinToString(" · ")

@Composable
internal fun sortOf(hit: Hit): String = when (hit.what) {
    Hit.What.ITEM -> kindName(hit.kind!!)
    Hit.What.FILE -> stringResource(R.string.search_file)
    Hit.What.QUICK_NOTE -> stringResource(R.string.search_quick_note)
    Hit.What.ADDRESS -> stringResource(R.string.search_address)
    Hit.What.NOTE -> stringResource(R.string.search_note)
    Hit.What.SHARED -> stringResource(R.string.search_shared)
}

@Composable
private fun nameOf(hit: Hit): String = hit.title.ifEmpty { sortOf(hit) }

/** The progress of what is no longer to be done. */
private val ENDED = setOf(Progress.COMPLETED, Progress.CANCELLED)
