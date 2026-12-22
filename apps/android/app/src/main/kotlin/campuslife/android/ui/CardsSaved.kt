package campuslife.android.ui

import android.os.Bundle
import campuslife.android.ui.CardsModel.Round
import campuslife.android.ui.CardsModel.State

/**
 * The review going on, for a process the system kills to leave behind ([CardsModel.restore]). A rating on its way to the
 * store is not saved as such: the card is asked about again, and passed over when the store has the rating.
 */
internal fun State.toBundle(): Bundle = Bundle().also { out ->
    out.putString(COURSE, course)
    out.putBoolean(OPEN, open)
    round?.let { round ->
        out.putBundle(
            ROUND,
            Bundle().apply {
                putString(ID, round.id)
                putString(COURSE, round.course)
                putBoolean(EVERY, round.every)
                putString(CARD, round.card)
                putString(FRONT, round.front)
                putBoolean(REVEALED, round.revealed)
                putInt(RATED, round.rated)
            },
        )
    }
}

/** What [toBundle] saved. */
internal fun cardsOf(saved: Bundle): State {
    val round = saved.getBundle(ROUND)?.let { of ->
        of.getString(ID)?.let { id ->
            Round(
                id,
                of.getString(COURSE),
                of.getBoolean(EVERY),
                of.getString(CARD),
                of.getString(FRONT).orEmpty(),
                revealed = of.getBoolean(REVEALED),
                rated = of.getInt(RATED),
            )
        }
    }
    return State(saved.getString(COURSE), round, open = round != null && saved.getBoolean(OPEN))
}

private const val COURSE = "course"
private const val OPEN = "open"
private const val ROUND = "round"
private const val ID = "id"
private const val EVERY = "every"
private const val CARD = "card"
private const val FRONT = "front"
private const val REVEALED = "revealed"
private const val RATED = "rated"
