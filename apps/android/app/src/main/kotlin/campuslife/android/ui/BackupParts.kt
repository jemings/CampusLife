package campuslife.android.ui

import androidx.annotation.StringRes
import campuslife.android.R
import campuslife.android.backup.Halt
import campuslife.android.backup.Stored
import campuslife.android.backup.isPassing
import campuslife.android.campus.Campus
import campuslife.android.data.StoreFolder
import campuslife.android.github.Found
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.Reach
import campuslife.android.github.Unfit
import campuslife.android.github.Wish
import campuslife.android.ui.BackupState.Choosing
import campuslife.android.ui.BackupState.Using
import campuslife.owner.Question
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A sentence of the app's, and what stands in its places: text, a number, or a sentence again. */
data class Sentence(@StringRes val id: Int, val of: List<Any> = emptyList()) {
    constructor(@StringRes id: Int, vararg of: Any) : this(id, of.toList())
}

/** One thing that is read or pressed on "데이터 백업" and "데이터 복원". The list of them, from the top, is all the screen knows of its state. */
sealed interface Part {
    data class Title(@StringRes val text: Int) : Part

    /** [asks] is that it is a question to the user, which is read out as it comes. */
    data class Line(val words: Sentence, val isWrong: Boolean = false, val asks: Boolean = false) : Part

    /** What the last thing the user did came to, and that GitHub is being [waited] for. It is read out as it changes. */
    data class Spoken(val lines: List<Line>, val waited: Boolean) : Part

    /** Something to press, which does [press]; the [loud] one is what the user most likely wants. */
    data class Button(val words: Sentence, val press: Press, val enabled: Boolean, val loud: Boolean = false) : Part

    /** "GitHub 연결 끊기", which says [what] it does and asks once more. Nothing that is under way keeps the user from it. */
    data class End(@StringRes val what: Int) : Part

    data class Search(val sought: String) : Part

    /** One of several alike, the one of this [key]; [press] is null where it can only be read. */
    data class Choice(val key: String, val words: Sentence, val press: Press?) : Part

    /** How far what is under way is, from 0 to 1, null where nobody can tell. */
    data class Progress(val share: Float?) : Part

    data class Row(val found: Found, val enabled: Boolean) : Part

    /** Where the name of a new repository is typed; the keyboard's own key makes it, if that [makes]. */
    data class NameField(val name: String, val makes: Boolean) : Part
}

/** What a [Part.Button] does. */
sealed interface Press {
    enum class Of(val does: BackupModel.() -> Unit) : Press {
        CONNECT(BackupModel::connect),
        CANCEL(BackupModel::cancel),
        LOOK(BackupModel::lookAgain),
        CHANGE(BackupModel::change),
        CHANGE_NOT(BackupModel::changeNot),
        KEEP(BackupModel::keep),
        USE_EVEN_SO(BackupModel::chooseEvenSo),
        USE_NONE(BackupModel::chooseNone),
        MAKE(BackupModel::make),
        BACK_UP(BackupModel::backUp),
    }

    /** Opens "데이터 복원". */
    data object ToRestore : Press

    enum class Restoring(val does: RestoreModel.() -> Unit) : Press {
        /** Opens "데이터 백업", which the screen does. */
        TO_BACKUP({}),
        LOOK(RestoreModel::look),
        EARLIER(RestoreModel::earlier),
        GIVE_UP(RestoreModel::giveUp),
    }

    data class Restore(val stored: Stored) : Press

    data class BringBack(val to: StoreFolder.Replaced) : Press

    /** Has this phone go on from the backup [commit]. */
    data class GoOn(val commit: String) : Press

    /** Opens [page] of GitHub's in the browser. */
    data class Open(val page: GitHubUrl) : Press
}

/**
 * What is read and pressed in [state], from the top; nothing else says it. [copies] is how the backup to the chosen repository stands,
 * null until that is read. [waited] is that the user has been back from GitHub for a
 * moment without an answer, and [sought] the name looked for among the repositories.
 */
fun partsOf(state: BackupState, copies: Copies? = null, waited: Boolean = false, sought: String = ""): List<Part> = buildList {
    spoken(state)
    when (state) {
        BackupState.Reading -> line(R.string.backup_reading)
        is BackupState.Unconnected -> {
            beforeConnecting()
            button(R.string.restore_open, Press.ToRestore)
        }
        is BackupState.AtGitHub -> {
            line(R.string.backup_under_way)
            if (waited || state.said != null) waysOn()
        }
        BackupState.NoBrowser -> {
            line(R.string.backup_said_no_browser)
            waysOn()
        }
        BackupState.Approving -> line(R.string.backup_approving)
        is BackupState.MustRenew -> {
            line(R.string.backup_renew)
            if (state.wished != null) line(R.string.backup_renew_wished, state.wished) else state.repository?.let { line(R.string.backup_renew_same, it) }
            button(R.string.backup_renew_press, Press.Of.CONNECT, loud = true)
            copies?.let { copied(it, goes = false) }
            add(Part.End(R.string.backup_end_what_ended))
        }
        BackupState.Ending -> line(R.string.backup_ending)
        is Choosing -> choosing(state, copies, sought)
        is Using -> {
            copies?.let { copying(state, it) }
            if (none { it is Part.Button && it.press == Press.ToRestore }) button(R.string.restore_open, Press.ToRestore, !state.asks)
            using(state)
        }
    }
}

/** How the backup stands, and what the user can do for it, where [state] is what is known of the repository. */
private fun MutableList<Part>.copying(state: Using, copies: Copies) {
    val free = !state.asks
    val isUsed = state.isUsed
    val doing = copies.doing
    val isStill = doing == Copies.Doing.Nothing
    copied(copies, goes = isUsed && isStill && !copies.isLate, holdsSome = state.note == Note.HOLDS_BACKUP)
    whyNot(state, copies)
    if (!isUsed) return
    if (isStill && copies.isLate) line(R.string.backup_rows_press)
    val question = (doing as? Copies.Doing.Halted)?.why as? Halt.Asks
    if (question != null) {
        button(R.string.restore_open, Press.ToRestore, free)
        add(Part.Button(Sentence(R.string.backup_go_on), Press.GoOn(question.commit), free))
    }
    button(R.string.backup_now, Press.Of.BACK_UP, free && (isStill || doing is Copies.Doing.Halted), loud = question == null)
}

/** Whether it may be written to, as far as GitHub said. */
private val Using.isUsed: Boolean get() = this !is Using.Refused && this !is Using.Moved

/** What is under way for the repository [using], or what keeps its backup from being newer. */
private fun MutableList<Part>.whyNot(using: Using, copies: Copies) {
    val doing = copies.doing
    // To one that may not be written to nothing comes by itself, and no answer of the user's lets it: what is under way ends alone.
    if (!using.isUsed && doing !is Copies.Doing.Under) return
    when (doing) {
        Copies.Doing.Nothing -> if (copies.isLate) line(R.string.backup_rows_not_begun)
        Copies.Doing.Awaited -> line(R.string.backup_rows_awaited)
        is Copies.Doing.Under -> if (doing.all == 0) line(R.string.backup_rows_looking) else line(R.string.backup_rows_sending, doing.sent, doing.all)
        is Copies.Doing.Halted -> {
            val asks = doing.why is Halt.Asks
            // How it is now is said with the repository.
            add(Part.Line(Sentence(if (doing.why is Halt.Unfit) R.string.backup_halt_unfit else wordsOf(doing.why)), isWrong = !asks, asks = asks))
            if (doing.why in LAST_STAYS && copies.last != null) line(R.string.backup_halt_last_stays)
        }
    }
}

/** What may have the user ask whether the last backup is still whole. */
private val LAST_STAYS = setOf<Halt>(Halt.Stopped.MADE_OTHERWISE, Halt.Stopped.UNSOUND, Halt.Stopped.FAILED)

/**
 * The last backup, what is other since, and what is in none. Whether the next one comes by itself is what [goes] says, and [holdsSome]
 * that the screen says of the repository that a backup was in it.
 */
private fun MutableList<Part>.copied(copies: Copies, goes: Boolean, holdsSome: Boolean = false) {
    add(Part.Title(R.string.backup_rows))
    if (copies.isLate) add(Part.Line(Sentence(R.string.backup_rows_late), isWrong = true))
    val last = copies.last
    val isKnown = last != null || copies.holdsNone && !holdsSome
    when {
        last != null -> line(R.string.backup_rows_last, DATE_AND_TIME.format(Instant.parse(last.at)), last.rows)
        isKnown -> line(R.string.backup_rows_none)
        else -> line(if ((copies.doing as? Copies.Doing.Halted)?.why.isPassing) R.string.backup_rows_unknown else R.string.backup_rows_unknown_still)
    }
    when {
        // How many rows are in no backup is not known either.
        !isKnown -> if (goes) line(R.string.backup_rows_soon)
        copies.waits > 0 -> line(if (goes) R.string.backup_rows_wait else R.string.backup_rows_left, copies.waits)
        last != null && copies.hasNoQuestion -> line(R.string.backup_rows_all)
    }
    line(R.string.backup_originals_not)
}

/** The last try found the backup to go on from, and none is looking for it again. */
private val Copies.hasNoQuestion: Boolean get() = doing == Copies.Doing.Nothing || doing is Copies.Doing.Halted && doing.why !is Halt.Asks

private fun MutableList<Part>.spoken(state: BackupState) {
    val said = state.said
    val lines = buildList {
        listOfNotNull(said, (state as? Choosing)?.awaited).distinct().forEach { add(Part.Line(wordsOf(it), isWrong = it != Said.Disconnected)) }
        (state as? Choosing.Listed)?.name?.fault?.let { add(Part.Line(wordsOf(it), isWrong = true)) }
        (state as? Using)?.note?.let { add(Part.Line(Sentence(wordsOf(it)))) }
    }
    add(Part.Spoken(lines, waited = state.asks))
    if (leftOf(said) != null) button(R.string.backup_valid_open, Press.Open(APPROVALS))
}

/** All the user has to know before the press. */
private fun MutableList<Part>.beforeConnecting() {
    add(Part.Title(R.string.backup_what))
    WHAT.forEach { line(it) }
    add(Part.Title(R.string.backup_how))
    HOW.forEach { line(it) }
    button(R.string.backup_connect, Press.Of.CONNECT, loud = true)
}

private fun MutableList<Part>.waysOn() {
    HOW.forEach { line(it) }
    button(R.string.backup_under_way_again, Press.Of.CONNECT, loud = true)
    button(R.string.backup_under_way_cancel, Press.Of.CANCEL)
}

private fun MutableList<Part>.using(state: Using) {
    val free = !state.asks
    val repository = state.chosen.repository
    add(Part.Title(R.string.backup_chosen))
    line(R.string.backup_repository, repository.name)
    state.chosen.account?.let { line(R.string.backup_account, it) }
    when (state) {
        is Using.Asked -> line(R.string.backup_standing_asked)
        is Using.Fit -> line(R.string.backup_chosen_private)
        is Using.Unknown -> line(R.string.backup_standing_not_told)
        is Using.Refused -> {
            add(Part.Line(Sentence(wordsOf(state.why)), isWrong = true))
            line(R.string.backup_unfit_now)
        }
        is Using.Moved -> {
            add(Part.Line(Sentence(R.string.backup_moved, state.to.name.substringBefore("/"), state.to.name), isWrong = true))
            add(Part.Button(Sentence(R.string.backup_moved_keep, state.to.name), Press.Of.KEEP, free))
        }
    }
    if (repository.made) line(R.string.backup_chosen_made)
    button(R.string.backup_look, Press.Of.LOOK, free)
    button(R.string.backup_change, Press.Of.CHANGE, free)
    add(Part.End(R.string.backup_end_what))
}

/** Why the repository [using] may not be written to, where GitHub has said so. */
private fun refusalOf(using: Using?): Unfit? = when (using) {
    is Using.Refused -> using.why
    is Using.Moved -> Unfit.TRANSFERRED
    is Using.Asked, is Using.Fit, is Using.Unknown, null -> null
}

/** The repositories the app sees, and the ways to one more. */
private fun MutableList<Part>.choosing(state: Choosing, copies: Copies?, sought: String) {
    val free = !state.asks
    val instead = state.instead?.chosen?.repository
    add(Part.Title(if (instead == null) R.string.backup_choose else R.string.backup_change))
    if (instead != null) {
        line(R.string.backup_change_what, instead.name)
        refusalOf(state.instead)?.let { add(Part.Line(Sentence(R.string.backup_unfit_of, instead.name, Sentence(wordsOf(it))), isWrong = true)) }
        if (copies != null) state.instead?.let { meanwhile(it, state.wish, copies) }
        button(R.string.backup_change_not, Press.Of.CHANGE_NOT, free)
    }
    when (state) {
        is Choosing.Unlisted -> Unit
        is Choosing.Uninstalled -> {
            line(R.string.backup_account, state.account)
            line(R.string.backup_install)
            line(R.string.backup_how_install)
            button(R.string.backup_install_open, Press.Open(GitHubConnection.INSTALL), loud = true)
            line(R.string.backup_install_none)
            button(R.string.backup_install_make, Press.Open(MAKE_AT_GITHUB))
        }
        is Choosing.Listed -> {
            line(R.string.backup_account, state.reach.account.login)
            // One that went to another account since is to be chosen anew.
            val others = state.reach.repositories.filter { it.id != instead?.id || it.ownerId != instead.ownerId }
            if (state.question == null) seen(others, state.reach, sought, free) else holdsOther(state.question, free)
            // In sight while the user reads of a repository that holds other things: a new one is what is recommended.
            making(state, free)
        }
    }
    button(R.string.backup_look, Press.Of.LOOK, free)
    if (instead == null) add(Part.End(R.string.backup_end_what))
}

/** Why [using], in place of which another is chosen, has had no backup for long. To wait for the one of [wish] stops its backups (D56). */
private fun MutableList<Part>.meanwhile(using: Using, wish: Wish?, copies: Copies) {
    if (copies.isLate) add(Part.Line(Sentence(R.string.backup_rows_late), isWrong = true))
    if (wish != null) line(R.string.backup_rows_apart, wish.name) else if (copies.isLate) whyNot(using, copies)
}

private fun MutableList<Part>.holdsOther(found: Found, free: Boolean) {
    add(Part.Line(Sentence(R.string.backup_other, found.name), asks = true))
    button(R.string.backup_other_not, Press.Of.USE_NONE, free)
    button(R.string.backup_other_use, Press.Of.USE_EVEN_SO, free)
}

/** The [repositories] of [reach] to choose from by name, searched by [sought] once there is more than one. */
private fun MutableList<Part>.seen(repositories: List<Found>, reach: Reach, sought: String, free: Boolean) {
    reach.narrow?.let { page ->
        line(R.string.backup_narrow)
        button(R.string.backup_narrow_open, Press.Open(page))
    }
    when {
        repositories.any { it.unfit == null } -> line(R.string.backup_seen)
        repositories.isNotEmpty() -> line(R.string.backup_seen_unfit)
        reach.unread -> Unit
        reach.repositories.isNotEmpty() -> line(R.string.backup_none_other)
        else -> line(R.string.backup_none_seen)
    }
    if (reach.unread) line(R.string.backup_unread)
    if (reach.more) line(R.string.backup_more_there)
    val several = repositories.size > 1
    val shown = if (several) repositories.filter { it.name.contains(sought.trim(), ignoreCase = true) } else repositories
    if (several) {
        add(Part.Search(sought))
        if (shown.isEmpty()) line(R.string.backup_search_none, sought.trim())
    }
    shown.forEach { add(Part.Row(it, free)) }
}

private fun MutableList<Part>.making(state: Choosing.Listed, free: Boolean) {
    add(Part.Title(R.string.backup_make))
    if (state.reach.makes) {
        add(Part.NameField(state.offered, free))
        button(R.string.backup_make_press, Press.Of.MAKE, free, loud = true)
    } else {
        line(R.string.backup_make_elsewhere)
    }
    button(R.string.backup_more, Press.Open(GitHubConnection.INSTALL))
}

internal fun MutableList<Part>.line(@StringRes id: Int, vararg of: Any) = add(Part.Line(Sentence(id, *of)))

internal fun MutableList<Part>.button(@StringRes id: Int, press: Press, enabled: Boolean = true, loud: Boolean = false) =
    add(Part.Button(Sentence(id), press, enabled, loud))

private fun wordsOf(said: Said): Sentence = when (said) {
    Said.Declined -> Sentence(R.string.backup_said_declined)
    Said.Late -> Sentence(R.string.backup_said_late)
    Said.NotThisOne -> Sentence(R.string.backup_said_not_this_one)
    Said.NotStored -> Sentence(R.string.backup_said_not_stored)
    Said.NoBrowser -> Sentence(R.string.backup_said_no_browser)
    Said.Disconnected -> Sentence(R.string.backup_said_disconnected)
    is Said.Trouble -> wordsOf(said.why)
    is Said.Refused -> Sentence(wordsOf(said.why)).let { why -> if (said.name == null) why else Sentence(R.string.backup_unfit_of, said.name, why) }
    is Said.StillValid -> Sentence(R.string.backup_said_valid, untilOf(said.left))
    is Said.MaybeMade -> Sentence(R.string.backup_said_maybe_made, said.name)
    is Said.NotMade -> Sentence(R.string.backup_said_not_made, said.name)
    is Said.NotSeen -> Sentence(R.string.backup_said_not_seen, said.name)
    is Said.NotDone -> wordsOf(said.why)
}

@StringRes
private fun wordsOf(note: Note): Int = when (note) {
    Note.HOLDS_BACKUP -> R.string.backup_said_holds_backup
    Note.MADE_BEFORE -> R.string.backup_said_made_before
}

private fun wordsOf(fault: NewName.Fault): Sentence = when (fault) {
    NewName.Fault.Taken -> Sentence(R.string.backup_said_name_taken)
    NewName.Fault.Refused -> Sentence(R.string.backup_said_name_refused)
    is NewName.Fault.Hidden -> Sentence(R.string.backup_said_hidden, fault.name)
}

internal fun wordsOf(trouble: GitHubTrouble): Sentence = when (trouble) {
    is GitHubTrouble.Unreached -> Sentence(R.string.backup_trouble_unreached)
    is GitHubTrouble.Offline -> Sentence(R.string.backup_trouble_offline)
    is GitHubTrouble.Slow -> Sentence(R.string.backup_trouble_slow)
    is GitHubTrouble.NotTrusted -> Sentence(R.string.backup_trouble_not_trusted)
    is GitHubTrouble.Limited -> Sentence(R.string.backup_trouble_limited, ((trouble.seconds + 59) / 60).toInt())
    is GitHubTrouble.Down -> Sentence(R.string.backup_trouble_down, trouble.status)
    is GitHubTrouble.Forbidden -> Sentence(R.string.backup_trouble_forbidden, trouble.status)
    is GitHubTrouble.Missing -> Sentence(R.string.backup_trouble_missing)
    is GitHubTrouble.Invalid -> Sentence(R.string.backup_trouble_invalid)
    is GitHubTrouble.NotKept -> leftOf(trouble)?.let { Sentence(R.string.backup_trouble_not_kept_valid, untilOf(it)) } ?: Sentence(R.string.backup_trouble_not_kept)
    is GitHubTrouble.Ended -> Sentence(R.string.backup_trouble_ended)
    is GitHubTrouble.AppRefused -> Sentence(R.string.backup_trouble_app)
    is GitHubTrouble.EmailUnconfirmed -> Sentence(R.string.backup_trouble_email)
    is GitHubTrouble.Strange -> Sentence(R.string.backup_trouble_strange)
}

/** Why no backup was made. Each says what can be done now. */
@StringRes
fun wordsOf(halt: Halt): Int = when (halt) {
    is Halt.Asks -> when (halt.question) {
        Question.ANOTHER_PHONE -> R.string.backup_halt_another_phone
        Question.BEHIND -> R.string.backup_halt_behind
        Question.UNREADABLE_HEAD -> R.string.backup_halt_unreadable
    }
    is Halt.Unfit -> wordsOf(halt.why)
    Halt.Stopped.NEWER_FORMAT -> R.string.backup_halt_newer
    Halt.Stopped.MADE_OTHERWISE -> R.string.backup_halt_otherwise
    Halt.Stopped.BRANCH_REFUSES -> R.string.backup_halt_branch
    Halt.Stopped.IN_THE_WAY -> R.string.backup_halt_in_the_way
    Halt.Stopped.UNSOUND -> R.string.backup_halt_unsound
    Halt.Stopped.FORBIDDEN -> R.string.backup_halt_forbidden
    Halt.Stopped.FAILED -> R.string.backup_halt_failed
    Halt.Passing.INTERRUPTED -> R.string.backup_halt_interrupted
    Halt.Passing.UNREACHED -> R.string.backup_halt_unreached
    Halt.Passing.CUT_OFF -> R.string.backup_halt_cut_off
    Halt.Passing.NOT_TRUSTED -> R.string.backup_halt_not_trusted
    Halt.Passing.LIMITED -> R.string.backup_halt_limited
    Halt.Passing.DOWN -> R.string.backup_halt_down
    Halt.Passing.STRANGE -> R.string.backup_halt_strange
    Halt.Passing.BUSY -> R.string.backup_halt_busy
}

@StringRes
fun wordsOf(unfit: Unfit): Int = when (unfit) {
    Unfit.PUBLIC -> R.string.backup_unfit_public
    Unfit.INTERNAL -> R.string.backup_unfit_internal
    Unfit.ARCHIVED -> R.string.backup_unfit_archived
    Unfit.DISABLED -> R.string.backup_unfit_disabled
    Unfit.READ_ONLY -> R.string.backup_unfit_read_only
    Unfit.GONE -> R.string.backup_unfit_gone
    Unfit.TRANSFERRED -> R.string.backup_unfit_transferred
    Unfit.UNSAID -> R.string.backup_unfit_unsaid
}

/** What GitHub may still take although it was given up here. */
private fun leftOf(said: Said?): Left.Valid? = when (said) {
    is Said.StillValid -> said.left
    is Said.Trouble -> leftOf(said.why)
    is Said.NotDone -> leftOf(said.why)
    else -> null
}

private fun leftOf(trouble: GitHubTrouble): Left.Valid? = (trouble as? GitHubTrouble.NotKept)?.left as? Left.Valid

private fun untilOf(left: Left.Valid): Sentence {
    val access = left.accessUntilMs?.let { DATE_AND_TIME.format(Instant.ofEpochMilli(it)) }
    val refresh = left.refreshUntilMs?.let { DATE_AND_TIME.format(Instant.ofEpochMilli(it)) }
    return when {
        access == null -> Sentence(R.string.backup_valid_unknown)
        refresh == null -> Sentence(R.string.backup_valid_access, access)
        else -> Sentence(R.string.backup_valid_refresh, access, refresh)
    }
}

/** Where a new repository is made on GitHub's own page, for who has none to show the app. */
private val MAKE_AT_GITHUB: GitHubUrl = GitHubUrl.web("/new?name=${NewName.PROPOSED}&visibility=private&owner=@me")

/** Where the user ends the approval at GitHub. */
private val APPROVALS: GitHubUrl = GitHubUrl.web("/settings/apps/authorizations")

private val WHAT = listOf(
    R.string.backup_what_goes,
    R.string.backup_what_ai,
    R.string.backup_what_plain,
    R.string.backup_what_two_step,
    R.string.backup_what_original,
)
private val HOW = listOf(R.string.backup_how_approve, R.string.backup_how_install, R.string.backup_how_back)

/** When a backup was made, or an approval ends, as a screen says it. */
internal val DATE_AND_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))
