package campuslife.android.ui

import androidx.annotation.StringRes
import campuslife.android.R
import campuslife.android.backup.Busy
import campuslife.android.backup.Restores
import campuslife.android.backup.Stored
import campuslife.android.github.Unfit
import campuslife.android.ui.RestoreState.Doing
import campuslife.android.ui.RestoreState.Question
import campuslife.android.ui.RestoreState.Said
import campuslife.android.ui.RestoreState.There
import campuslife.owner.Refusal
import java.time.Instant

/** What is read and pressed on "데이터 복원", from the top; nothing else says it. */
fun partsOf(state: RestoreState): List<Part> = buildList {
    val doing = state.doing
    if (doing != null) {
        doing(doing)
        return@buildList
    }
    add(Part.Spoken(saidLines(state), waited = state.there == There.Asked))
    when (val there = state.there) {
        There.Asked -> Unit
        There.Unconnected -> {
            line(R.string.restore_unconnected)
            button(R.string.restore_to_backup, Press.Restoring.TO_BACKUP, loud = true)
        }
        is There.Failed -> button(R.string.backup_look, Press.Restoring.LOOK)
        is There.Found -> found(there.look, state.earlier)
    }
    add(Part.Title(R.string.restore_what))
    WHAT.forEach { line(it) }
    if (state.replaced.isNotEmpty()) {
        add(Part.Title(R.string.restore_back))
        line(R.string.restore_back_what)
        state.replaced.forEach { add(Part.Choice("replaced-${it.at}", Sentence(R.string.restore_back_one, DATE_AND_TIME.format(it.at), it.records), Press.BringBack(it))) }
    }
}

private fun saidLines(state: RestoreState): List<Part.Line> = buildList {
    state.said?.let { said ->
        add(Part.Line(wordsOf(said), isWrong = said !is Said.Begun && said != Said.GivenUp))
        if (said !is Said.Begun) add(Part.Line(Sentence(R.string.restore_untouched)))
        if (said is Said.Begun && said.isRestored) add(Part.Line(Sentence(R.string.restore_begun_originals)))
    }
    (state.there as? There.Failed)?.let { add(Part.Line(wordsOf(it.why), isWrong = true)) }
}.distinct()

private fun MutableList<Part>.doing(doing: Doing) {
    // What changes all the time stands apart, or a screen reader would say nothing else.
    add(Part.Spoken(listOf(Part.Line(Sentence(wordsOf(doing)))), waited = false))
    add(Part.Progress(shareOf(doing)))
    when (val step = (doing as? Doing.Under)?.step) {
        is Restores.Step.Fetching -> step.progress.run {
            line(R.string.restore_fetched, done, all)
            if (waits > 0) line(R.string.restore_limited, ((waits + 59) / 60).toInt())
        }
        is Restores.Step.Writing -> line(R.string.restore_written, step.done, step.all)
        else -> Unit
    }
    if (doing != Doing.Ending) button(R.string.restore_give_up, Press.Restoring.GIVE_UP)
}

/** How much of the two halves of the way, fetching and writing, is behind; null where that is not known. */
private fun shareOf(doing: Doing): Float? = when (val step = (doing as? Doing.Under)?.step) {
    is Restores.Step.Fetching -> if (step.progress.all == 0) null else step.progress.done / (2f * step.progress.all)
    is Restores.Step.Writing -> if (step.all == 0L) null else 0.5f + step.done / (2f * step.all)
    Restores.Step.Queued, is Restores.Step.Waiting, null -> null
}

private fun MutableList<Part>.found(look: Restores.Look, earlier: RestoreState.Earlier?) {
    add(Part.Title(R.string.restore_newest))
    line(R.string.backup_repository, look.repository)
    look.open?.let { add(Part.Line(Sentence(openWords(it)), isWrong = true)) }
    val newest = look.newest
    val said = newest?.said
    when {
        newest == null -> line(R.string.restore_no_backup)
        said == null -> line(wordsOf(newest.why ?: Refusal.BROKEN_MANIFEST))
        else -> {
            add(Part.Line(wordsOf(said)))
            add(Part.Button(Sentence(R.string.restore_press), Press.Restore(newest), enabled = true, loud = true))
        }
    }
    if (newest == null) return
    if (earlier == null) {
        button(R.string.restore_earlier, Press.Restoring.EARLIER)
        return
    }
    add(Part.Title(R.string.restore_earlier))
    if (earlier.backups.isEmpty() && !earlier.asks && earlier.why == null && !earlier.more) line(R.string.restore_earlier_none)
    earlier.backups.forEach { add(choiceOf(it)) }
    earlier.why?.let { add(Part.Line(wordsOf(it), isWrong = true)) }
    if (earlier.asks) line(R.string.restore_earlier_asked) else if (earlier.more) button(R.string.restore_earlier_more, Press.Restoring.EARLIER)
}

/** One that cannot be restored says why, and is not pressed. */
private fun choiceOf(stored: Stored): Part.Choice =
    stored.said?.let { Part.Choice(stored.commit, wordsOf(it), Press.Restore(stored)) }
        ?: Part.Choice(stored.commit, Sentence(wordsOf(stored.why ?: Refusal.BROKEN_MANIFEST)), null)

private fun wordsOf(backup: Stored.Said) = Sentence(R.string.restore_backup, DATE_AND_TIME.format(Instant.parse(backup.at)), backup.phone, backup.rows)

@StringRes
private fun wordsOf(doing: Doing): Int = when (doing) {
    Doing.Preparing -> R.string.restore_preparing
    Doing.Ready -> R.string.restore_ready
    Doing.Ending -> R.string.restore_ending
    is Doing.Under -> when (val step = doing.step) {
        Restores.Step.Queued -> R.string.restore_queued
        is Restores.Step.Fetching -> R.string.restore_fetching
        is Restores.Step.Writing -> R.string.restore_writing
        is Restores.Step.Waiting -> if (step.busy == Busy.RECORDING) R.string.restore_waits_recording else R.string.restore_waits_writing
    }
}

private fun wordsOf(said: Said): Sentence = when (said) {
    is Said.Trouble -> wordsOf(said.why)
    is Said.Closed -> Sentence(wordsOf(said.why))
    is Said.NotRestored -> Sentence(wordsOf(said.why))
    Said.NoRoom -> Sentence(R.string.restore_no_room)
    Said.NotStored -> Sentence(R.string.restore_not_stored)
    Said.Recording -> Sentence(R.string.restore_recording)
    Said.NewerThere -> Sentence(R.string.restore_newer_there)
    Said.GivenUp -> Sentence(R.string.restore_given_up)
    Said.NotWhole -> Sentence(R.string.restore_back_damaged)
    is Said.Begun -> Sentence(if (said.isRestored) R.string.restore_begun else R.string.restore_back_begun, said.records)
}

@StringRes
internal fun wordsOf(why: Refusal): Int = when (why) {
    Refusal.NO_BACKUP -> R.string.restore_no_backup
    Refusal.NEWER_FORMAT -> R.string.restore_newer_format
    Refusal.BROKEN_MANIFEST -> R.string.restore_broken_manifest
    Refusal.BROKEN_ROW -> R.string.restore_broken_row
    Refusal.TOO_LARGE -> R.string.restore_too_large
    Refusal.WRONG_PATH -> R.string.restore_wrong_path
    Refusal.NEWER_ROW -> R.string.restore_newer_row
    Refusal.NOT_WHOLE -> R.string.restore_not_whole
}

/** What a repository is that can be read all the same. */
@StringRes
private fun openWords(why: Unfit): Int = when (why) {
    Unfit.PUBLIC -> R.string.restore_open_public
    Unfit.INTERNAL -> R.string.restore_open_internal
    else -> R.string.restore_open_no_backup
}

/** What [question] asks: its title, what is to be known, and what the press for it says. */
class Asking(@param:StringRes val title: Int, val lines: List<Sentence>, @param:StringRes val confirm: Int)

fun askingOf(question: Question): Asking = when (question) {
    is Question.Replace -> Asking(
        if (question.records > 0) R.string.restore_ask else R.string.restore_ask_large,
        buildList {
            add(Sentence(R.string.restore_ask_backup, wordsOf(question.backup)))
            if (question.records > 0) {
                add(Sentence(R.string.restore_ask_phone, question.records))
                add(Sentence(R.string.restore_ask_replaced))
            }
            if (question.isLarge) add(question.others?.let { Sentence(R.string.restore_ask_others, it / 1_000_000) } ?: Sentence(R.string.restore_ask_others_untold))
        },
        R.string.restore_ask_press,
    )
    is Question.Newer -> Asking(R.string.restore_newer_items, listOf(Sentence(R.string.restore_newer_items_what, question.items)), R.string.restore_ask_press)
    is Question.BringBack -> Asking(
        R.string.restore_back_ask,
        listOf(
            Sentence(R.string.restore_back_ask_to, Sentence(R.string.restore_back_one, DATE_AND_TIME.format(question.to.at), question.to.records)),
            Sentence(R.string.restore_ask_phone, question.records),
            Sentence(R.string.restore_back_ask_what),
        ),
        R.string.restore_back_press,
    )
}

private val WHAT = listOf(R.string.restore_what_anew, R.string.restore_what_originals)
