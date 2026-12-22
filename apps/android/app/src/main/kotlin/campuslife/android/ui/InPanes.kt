package campuslife.android.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import campuslife.android.campus.Campus

/** The screens as they are, called as they will be once they lie in panes. */
@Composable
fun InboxScreen(
    layout: AppLayout,
    model: InboxModel,
    modifier: Modifier = Modifier,
    sources: EvidenceSources? = null,
    list: LazyListState = rememberLazyListState(),
    onOpenItem: (String) -> Unit = {},
) = InboxScreen(model, modifier.besideHinge(layout.hinge), sources, list, onOpenItem)

@Composable
fun CampusScreen(layout: AppLayout, model: CampusModel, modifier: Modifier = Modifier) = CampusScreen(model, modifier.besideHinge(layout.hinge))

@Composable
fun CaptureScreen(
    layout: AppLayout,
    model: CaptureModel,
    materials: MaterialsModel,
    timetable: Campus.Timetable,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewer: MaterialViewer = PlatformViewer,
    camera: CameraView? = null,
) = CaptureScreen(model, materials, timetable, onPair, onSettings, modifier.besideHinge(layout.hinge), viewer, camera)
