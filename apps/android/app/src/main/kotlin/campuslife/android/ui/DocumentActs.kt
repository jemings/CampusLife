package campuslife.android.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import campuslife.android.keys.Act
import campuslife.android.keys.Does
import kotlin.math.pow
import kotlinx.coroutines.launch

internal const val MIN_ZOOM = 1f
internal const val MAX_ZOOM = 4f

/** What a key, or one notch of a wheel, makes larger. */
private const val ZOOM_STEP = 1.25f

/** How far one notch of a wheel moves what it turns: what Android moves a list by. */
private val WHEEL_STEP = 64.dp

/** How much of a screenful stays as a text without pages is turned. */
private const val PAGE_KEPT = 0.1f

/** The keys that turn the [count] pages of [list], one for each of its rows. */
@Composable
internal fun PageActs(list: LazyListState, count: Int) {
    val scope = rememberCoroutineScope()
    fun turn(by: Int) {
        scope.launch { list.scrollToItem((list.firstVisibleItemIndex + by).coerceIn(0, maxOf(0, count - 1))) }
    }
    Does(Act.PAGE_PREVIOUS) { turn(-1) }
    Does(Act.PAGE_NEXT) { turn(1) }
}

/** The same keys over a [list] that is no pages: a screenful at a time. */
@Composable
internal fun ScreenfulActs(list: LazyListState) {
    val scope = rememberCoroutineScope()
    fun turn(by: Int) {
        scope.launch { list.scrollBy(by * list.layoutInfo.viewportSize.height * (1 - PAGE_KEPT)) }
    }
    Does(Act.PAGE_PREVIOUS) { turn(-1) }
    Does(Act.PAGE_NEXT) { turn(1) }
}

/** The keys that zoom; [onZoom] as in [zooms]. */
@Composable
internal fun ZoomActs(onZoom: ((Float) -> Float) -> Unit) {
    Does(Act.ZOOM_IN) { onZoom { within(it * ZOOM_STEP) } }
    Does(Act.ZOOM_OUT) { onZoom { within(it / ZOOM_STEP) } }
    Does(Act.ZOOM_RESET) { onZoom { MIN_ZOOM } }
}

internal fun within(zoom: Float): Float = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)

/** A wheel with Ctrl held zooms what is under it, and with Shift moves it [sideways], where it may turn no other way. */
internal fun Modifier.wheels(sideways: ScrollState, onZoom: ((Float) -> Float) -> Unit): Modifier = pointerInput(sideways) {
    awaitPointerEventScope {
        while (true) {
            val (event, notches) = awaitWheel()
            when {
                event.keyboardModifiers.isCtrlPressed -> onZoom { within(it * ZOOM_STEP.pow(-notches)) }
                event.keyboardModifiers.isShiftPressed -> sideways.dispatchRawDelta(notches * WHEEL_STEP.toPx())
                else -> continue
            }
            event.changes.forEach { it.consume() }
        }
    }
}

/** The next turn of the wheel, before what it lies over scrolls by it: how many notches towards the user. */
private suspend fun AwaitPointerEventScope.awaitWheel(): Pair<PointerEvent, Float> {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val notches = event.changes.sumOf { it.scrollDelta.y.toDouble() }.toFloat()
        if (event.type == PointerEventType.Scroll && notches != 0f) return event to notches
    }
}
