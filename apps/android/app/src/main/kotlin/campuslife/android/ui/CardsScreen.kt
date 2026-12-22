package campuslife.android.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import campuslife.android.R

/** The tag of the list of "카드 복습". */
const val CARDS_LIST = "cards-list"

/** The tag of a review: the card asked about, or its end. */
const val CARDS_ROUND = "cards-round"

@Suppress("UNUSED_PARAMETER")
@Composable
fun CardsScreen(
    layout: AppLayout,
    model: CardsModel,
    sources: EvidenceSources,
    modifier: Modifier = Modifier,
    list: LazyListState = rememberLazyListState(),
    onOpenItem: (String) -> Unit = {},
) {
    Text(stringResource(R.string.cards_none), modifier)
}
