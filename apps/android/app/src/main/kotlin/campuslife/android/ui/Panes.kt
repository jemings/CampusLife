package campuslife.android.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect

/** Stub: the list or the detail, and in two panes the list alone. */
@Composable
fun Panes(
    layout: AppLayout,
    detailOpen: Boolean,
    modifier: Modifier = Modifier,
    list: @Composable () -> Unit,
    detail: @Composable () -> Unit,
) {
    Row(modifier.fillMaxSize()) { if (detailOpen) detail() else list() }
}

/** Stub. */
fun Modifier.besideHinge(hinge: Rect?): Modifier = this

const val LIST_PANE = "list-pane"
const val DETAIL_PANE = "detail-pane"
