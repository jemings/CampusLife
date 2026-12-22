package campuslife.android.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import campuslife.android.campus.Campus

/** The screens as they are, called as they will be once they lie in panes. */

@Composable
fun CampusScreen(layout: AppLayout, model: CampusModel, modifier: Modifier = Modifier) = CampusScreen(model, modifier.besideHinge(layout.hinge))
