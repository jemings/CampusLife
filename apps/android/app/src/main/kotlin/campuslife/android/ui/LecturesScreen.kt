package campuslife.android.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** The tag of the list of lectures. */
const val LECTURES_LIST = "lectures-list"

/** The tag of a lecture's page: its note, and in one pane what the lecture has after it. */
const val LECTURE_PAGE = "lecture-page"

/** The tag of the list of what a lecture has, beside its page. */
const val LECTURE_MATERIALS = "lecture-materials"

@Composable
fun LecturesScreen(
    layout: AppLayout,
    model: LecturesModel,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    list: LazyListState = rememberLazyListState(),
    page: LazyListState = rememberLazyListState(),
    viewer: MaterialViewer = PlatformViewer,
) = Panes(layout, detailOpen = false, modifier, list = {}, detail = {})
