package campuslife.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import kotlin.math.ceil
import kotlin.math.floor

/**
 * A list and what is open of it (#15 decision 14): side by side where [layout] has room for two, each with half or parted
 * at the hinge, and else the detail once it is open ([detailOpen]) and the list until then. Each keeps its one place here
 * whichever way [layout] goes, so what a pane remembers stays as the window changes. A pane not shown remembers nothing:
 * what is to outlive it is kept by the caller. A screen reader tells of [detailTitle] as it changes.
 */
@Composable
fun Panes(
    layout: AppLayout,
    detailOpen: Boolean,
    modifier: Modifier = Modifier,
    detailTitle: String? = null,
    listTitle: String? = null,
    list: @Composable () -> Unit,
    detail: @Composable () -> Unit,
) {
    val listShown = layout.twoPanes || !detailOpen
    val detailShown = layout.twoPanes || detailOpen
    Layout(
        content = {
            Pane(LIST_PANE, listTitle) { if (listShown) list() }
            Pane(DETAIL_PANE, detailTitle) { if (detailShown) detail() }
        },
        modifier = modifier.fillMaxSize(),
    ) { (first, second), room ->
        layout(room.maxWidth, room.maxHeight) {
            val (start, end) = if (layout.twoPanes) {
                parted(left(), room.maxWidth, layout.hinge) ?: halves(room.maxWidth)
            } else {
                widest(left(), room.maxWidth, layout.hinge).let { it to it }
            }
            if (listShown) first.measure(start.by(room.maxHeight)).place(start.from, 0)
            if (detailShown) second.measure(end.by(room.maxHeight)).place(end.from, 0)
        }
    }
}

/** A screen reader reads a pane to its end before the next: side by side they are otherwise read across, line by line. */
@Composable
private fun Pane(tag: String, title: String? = null, content: @Composable () -> Unit) {
    val told = Modifier.semantics {
        isTraversalGroup = true
        if (title != null) paneTitle = title
    }
    Box(Modifier.testTag(tag).then(told)) { content() }
}

/** What is alone in a destination lies on the wider side of a [hinge] that parts the window, so that none of it is on it. */
fun Modifier.besideHinge(hinge: Rect?): Modifier = if (hinge == null) {
    this
} else {
    layout { measurable, room ->
        layout(room.maxWidth, room.maxHeight) {
            val side = widest(left(), room.maxWidth, hinge)
            measurable.measure(side.by(room.maxHeight)).place(side.from, 0)
        }
    }
}

/** A stretch across what is laid out, from its own left. */
private data class Side(val from: Int, val to: Int) {
    val width: Int get() = to - from

    fun by(height: Int): Constraints = Constraints.fixed(width, height)
}

/** Where what is laid out begins in the window, whose measure the hinge's place is given in. */
private fun Placeable.PlacementScope.left(): Float = coordinates?.positionInWindow()?.x ?: 0f

/** The two sides of [hinge], when any of it lies within [width] from [left]. */
private fun parted(left: Float, width: Int, hinge: Rect?): Pair<Side, Side>? {
    if (hinge == null || hinge.right <= left || hinge.left >= left + width) return null
    val start = floor(hinge.left - left).toInt().coerceAtLeast(0)
    val end = ceil(hinge.right - left).toInt().coerceAtMost(width)
    return Side(0, start) to Side(end, width)
}

private fun halves(width: Int): Pair<Side, Side> = Side(0, width / 2) to Side(width / 2, width)

private fun widest(left: Float, width: Int, hinge: Rect?): Side =
    parted(left, width, hinge)?.let { (start, end) -> if (end.width > start.width) end else start } ?: Side(0, width)

const val LIST_PANE = "list-pane"
const val DETAIL_PANE = "detail-pane"
