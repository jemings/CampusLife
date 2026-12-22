package campuslife.android.ui

import android.os.Bundle

internal fun CardsModel.State.toBundle(): Bundle = Bundle()

@Suppress("UNUSED_PARAMETER")
internal fun cardsOf(saved: Bundle): CardsModel.State = CardsModel.State()
