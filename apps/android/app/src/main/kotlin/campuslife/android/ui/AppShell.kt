package campuslife.android.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.focusable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fitInside
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteItem
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.WindowInsetsRulers
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import kotlinx.coroutines.flow.first

/** The tag of the count of what waits on the user in the Inbox. */
const val INBOX_BADGE = "inbox_badge"

/** A rail's item is at least this tall, and this far from the next: Material's sizes for a collapsed rail. */
private val RAIL_ITEM_HEIGHT = 64.dp
private val RAIL_ITEM_GAP = 4.dp

/**
 * The frame every destination shows in (#15): [layout] puts the way to the others below or beside it. A rail holds them
 * all; a bar holds five, and "더보기" above holds the rest beside the name of the one [shown] (decision 16). [status]
 * stays above every destination. A keyboard covers a bar as it comes, and a destination reaches down to it.
 * [content] keeps its one place here whichever way [layout] goes, so what a destination remembers stays as the window
 * changes, and is given the layout as it holds in that place, between the hinge and what the rail leaves.
 */
@Composable
fun AppShell(
    layout: AppLayout,
    shown: Destination,
    onGo: (Destination) -> Unit,
    awaiting: Int,
    status: List<StatusLine>,
    /** Opens the search, which the top of every destination leads to; null where there is none. */
    onSearch: (() -> Unit)? = null,
    /** Whether the search is what shows: it has a top of its own. */
    searching: Boolean = false,
    content: @Composable (AppLayout) -> Unit,
) {
    val focus = remember { ShellFocus() }
    ShellActs(focus, onGo, onSearch.takeUnless { searching })
    KeepsFocus(focus)
    NavigationSuiteScaffold(
        modifier = Modifier.outlinesFocus(focus),
        navigationSuiteType = layout.navigation,
        navigationItems = {
            if (layout.rail) {
                RailItems(layout, shown, onGo, awaiting, onSearch)
            } else {
                for (each in Destination.entries.filter { it.inBar }) NavigationItem(layout, each, shown, onGo, awaiting)
            }
        },
    ) {
        var sides by remember { mutableStateOf<Pair<Float, Float>?>(null) }
        val place = Modifier.onGloballyPositioned { at -> sides = at.positionInWindow().x.let { it to it + at.size.width } }
        val least = with(LocalDensity.current) { LEAST_PANE.toPx() }
        // Measured by where they are in the window: a padding would add the keyboard to the bar it covers.
        Column(Modifier.fillMaxSize().fitInside(WindowInsetsRulers.SafeDrawing.current).then(place)) {
            if (!layout.rail && !searching) TopRow(shown, onGo, onSearch)
            StatusArea(status)
            CompositionLocalProvider(LocalShellFocus provides focus) {
                Column(Modifier.focusArea(focus.content)) { content(sides?.let { (left, right) -> layout.within(left, right, least) } ?: layout) }
            }
        }
    }
}

/**
 * [lines] in at most half of what is left, and scrolled in it, so that what is below has room in the lowest window. A
 * keyboard scrolls only around what has focus, and a line may have nothing that takes it, so the area does while there is
 * more of it.
 *
 * The area keeps how far it is scrolled as its lines change, which would leave one that begins out of sight. So it goes to
 * the top for one that begins there, and with [each] to whichever begins, which a screen reader then tells of too. It moves
 * for no other change, as for a line that says something else, and not while the user scrolls it: to a line that begins
 * then it goes once they let go, if the line is still there.
 */
@Composable
internal fun StatusArea(lines: List<StatusLine>, each: Boolean = false) {
    val scroll = rememberScrollState()
    val keys = lines.map { it.key }
    var had by rememberSaveable { mutableStateOf(keys) }
    val heights = remember { mutableStateMapOf<String, Int>() }
    LaunchedEffect(keys) {
        val begins = (if (each) keys else keys.take(1)).firstOrNull { it !in had }
        heights.keys.retainAll(keys.toSet())
        if (begins != null) {
            val above = keys.takeWhile { it != begins }
            // Once it is laid out too, before which there is nothing to scroll to, and once the user has let go.
            val (sizes) = snapshotFlow { (above + begins).map { heights[it] } to scroll.isScrollInProgress }
                .first { (sizes, held) -> null !in sizes && !held }
            scroll.scrollTo(sizes.filterNotNull().dropLast(1).sum())
        }
        // Only now: when another line leaves meanwhile this starts over, and still has to go there.
        had = keys
    }
    val focus = remember { MutableInteractionSource() }
    // Before it is measured its end is not known, and maxValue is not 0.
    val more = scroll.viewportSize > 0 && scroll.maxValue > 0
    val told = if (each) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
    Box(Modifier.atMostHalf().then(told).indication(focus, LocalIndication.current).verticalScroll(scroll).focusable(more, focus)) {
        Column {
            for (line in lines) {
                key(line.key) {
                    Box(Modifier.onSizeChanged { heights[line.key] = it.height }) { line.content() }
                }
            }
        }
    }
}

private fun Modifier.atMostHalf(): Modifier = layout { measurable, room ->
    val placed = measurable.measure(room.copy(maxHeight = room.maxHeight / 2))
    layout(placed.width, placed.height) { placed.place(0, 0) }
}

/**
 * Every destination in a rail. Material's rail does not scroll, and a low window or large type leaves no room for all of
 * them, so they scroll here, with the one [shown] in view.
 */
@Composable
private fun RailItems(layout: AppLayout, shown: Destination, onGo: (Destination) -> Unit, awaiting: Int, onSearch: (() -> Unit)?) {
    val scroll = rememberScrollState()
    val selected = remember { BringIntoViewRequester() }
    LaunchedEffect(shown, scroll.viewportSize) { selected.bringIntoView() }
    // A screen reader counts the places that are a group's own children, so the group is this column, not the rail around it.
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (onSearch != null) SearchButton(onSearch)
        Column(Modifier.selectableGroup().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(RAIL_ITEM_GAP)) {
            for (each in Destination.entries) {
                val place = Modifier.heightIn(min = RAIL_ITEM_HEIGHT)
                NavigationItem(layout, each, shown, onGo, awaiting, if (each == shown) place.bringIntoViewRequester(selected) else place)
            }
        }
    }
}

@Composable
private fun SearchButton(onSearch: () -> Unit) =
    IconButton(onClick = onSearch) { Icon(painterResource(R.drawable.ic_search), stringResource(R.string.search)) }

@Composable
private fun NavigationItem(
    layout: AppLayout,
    destination: Destination,
    shown: Destination,
    onGo: (Destination) -> Unit,
    awaiting: Int,
    modifier: Modifier = Modifier,
) {
    val waiting = if (destination == Destination.INBOX) awaiting else 0
    val badge: (@Composable () -> Unit)? = if (waiting > 0) {
        { Badge { Text("$waiting", Modifier.testTag(INBOX_BADGE)) } }
    } else {
        null
    }
    NavigationSuiteItem(
        selected = destination == shown,
        onClick = { onGo(destination) },
        icon = { Icon(painterResource(destination.icon), contentDescription = null) },
        label = {
            Text(stringResource(destination.label), textAlign = TextAlign.Center, maxLines = if (layout.rail) Int.MAX_VALUE else 1)
        },
        modifier = modifier,
        navigationSuiteType = layout.navigation,
        badge = badge,
    )
}

/** The name of the destination [shown], which the bar may not hold, and the ones the bar has no room for. */
@Composable
private fun TopRow(shown: Destination, onGo: (Destination) -> Unit, onSearch: (() -> Unit)?) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(shown.label),
            Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
        )
        if (onSearch != null) SearchButton(onSearch)
        Box {
            IconButton(onClick = { open = true }) { Icon(painterResource(R.drawable.ic_more), stringResource(R.string.nav_more)) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (each in Destination.entries.filterNot { it.inBar }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(each.label)) },
                        onClick = {
                            open = false
                            onGo(each)
                        },
                        leadingIcon = { Icon(painterResource(each.icon), contentDescription = null) },
                    )
                }
            }
        }
    }
}
