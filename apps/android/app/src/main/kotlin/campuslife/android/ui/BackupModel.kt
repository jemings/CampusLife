package campuslife.android.ui

import android.util.Log
import campuslife.android.backup.LastBackup
import campuslife.android.github.Connection
import campuslife.android.github.Found
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubConnection.Returned
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Repositories
import campuslife.android.github.Repositories.Choice
import campuslife.android.github.Repositories.Wished
import campuslife.android.github.Unfit
import campuslife.android.github.chosen
import campuslife.android.github.tokens
import campuslife.android.ui.BackupState.Approving
import campuslife.android.ui.BackupState.AtGitHub
import campuslife.android.ui.BackupState.Choosing
import campuslife.android.ui.BackupState.Ending
import campuslife.android.ui.BackupState.MustRenew
import campuslife.android.ui.BackupState.NoBrowser
import campuslife.android.ui.BackupState.Reading
import campuslife.android.ui.BackupState.Unconnected
import campuslife.android.ui.BackupState.Using
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * "데이터 백업" (#312): connecting GitHub, choosing the repository and ending it; the backups themselves are made by [copying] in the
 * background. GitHub is asked here only for a press, or as the screen comes to the front while there is a connection; nothing repeats by
 * itself. The work runs in [scope], off the main thread in the app, one thing after another; only [disconnect] waits for none of it.
 */
class BackupModel(private val connection: GitHubConnection, private val scope: CoroutineScope, private val copying: Copying? = null) {
    /** How the backup to the chosen repository stands; null where there is none, and until it is read. */
    val copies: StateFlow<Copies?> = (copying?.copies ?: flowOf(null)).stateIn(scope, SharingStarted.WhileSubscribed(STAYS_MS), null)

    /** What is known of the last backup; null until that is read. */
    val last: StateFlow<LastBackup?> = (copying?.last ?: flowOf(LastBackup.None(hadOne = false))).stateIn(scope, SharingStarted.WhileSubscribed(STAYS_MS), null)

    /** Null until it is read. */
    val connected: StateFlow<Connection?> = connection.state

    private val current = MutableStateFlow<BackupState>(Reading)
    val state: StateFlow<BackupState> = current.asStateFlow()

    private val came = MutableStateFlow(false)

    /** The browser came back, and the app is to open this screen, until [shown]. */
    val arrived: StateFlow<Boolean> = came.asStateFlow()

    /** What was asked for since the last [disconnect]; what an older [Turn] finds is no longer shown. */
    @Volatile
    private var since = Since()

    private class Since {
        val turns = Mutex()
        val lookWaits = AtomicBoolean()
    }

    /** Counts the times the screen came to the front or left it: an answer to a question from before is no longer shown as how it is now. */
    private val fronts = AtomicInteger()

    init {
        // The backup, which asks GitHub too, may be who finds that the approval has ended.
        scope.launch {
            connection.state.collect { now ->
                if (now is Connection.MustRenew) current.update { if (!it.asks && (it is Using || it is Choosing)) it.at(now, null) else it }
            }
        }
    }

    /** "지금 백업". */
    fun backUp() = copy { backUp() }

    /** "이 휴대폰의 내용으로 이어 가기", over the backup [commit]. */
    fun goOnFrom(commit: String) = copy { goOnFrom(commit) }

    /** A press like another: what was said before is over. */
    private fun copy(step: Copying.() -> Unit) {
        current.update { it.unsaid() }
        copying?.let { scope.launch { it.step() } }
    }

    /** "데이터 백업" is to be seen, whatever is open. */
    fun open() {
        came.value = true
    }

    /** The screen came to the front: after a page of GitHub's, what it shows may have changed. */
    fun look() {
        unseen()
        val since = since
        if (since.lookWaits.getAndSet(true)) return
        current.update { it.asked() }
        work {
            since.lookWaits.set(false)
            lookNow()
        }
    }

    /** "다시 확인": a look that the user asks for, and so what the press before came to is over. */
    fun lookAgain() {
        current.update { it.unsaid() }
        look()
    }

    /** The screen left the front. */
    fun unseen() {
        fronts.incrementAndGet()
        current.update {
            when (it) {
                is Using.Asked -> it
                is Using -> it.doubted()
                is Choosing -> it.with(it.news, it.instead?.doubted())
                else -> it
            }
        }
    }

    /** A press on "GitHub 연결", and on "다시 연결". */
    fun connect() {
        val from = current.value
        work {
            if (isOver(from) || connection.now().tokens != null) return@work
            show(AtGitHub(approval.begin()))
        }
    }

    /** The browser came back with [address], which anybody can have sent. */
    fun returned(address: String) {
        came.value = true
        work {
            if (connection.awaits(address)) show(Approving)
            when (connection.returned(address)) {
                Returned.APPROVED -> {
                    lookNow()
                    // With the app installed nowhere there is nothing to choose from: the next page is the one that installs it.
                    change { if (it is Choosing.Uninstalled) it.copy(page = GitHubConnection.INSTALL) else it }
                }
                Returned.DECLINED -> rest(Said.Declined)
                Returned.LATE -> rest(Said.Late)
                Returned.NOT_OURS -> if (connection.now() is Connection.UnderWay) rest(Said.NotThisOne) else lookNow()
            }
        }
    }

    fun cancel() {
        val from = current.value
        work {
            if (isOver(from)) return@work
            connection.cancel()
            rest(null)
        }
    }

    fun choose(found: Found) = press<Choosing.Listed>({ it.fresh() }, Said::NotDone) { choose(it.reach.account.login, found, evenSo = false) }

    /** The repository that holds other things is chosen all the same. */
    fun chooseEvenSo() = press<Choosing.Listed>({ if (it.question == null) it else it.fresh() }, Said::NotDone) { from ->
        from.question?.let { choose(from.reach.account.login, it, evenSo = true) }
    }

    fun chooseNone() = press<Choosing.Listed>({ it.copy(question = null) })

    /** Of the name before, only that GitHub has one which the app does not see stays as true while another is typed. */
    fun rename(name: String) = current.update {
        if (it is Choosing.Listed) it.copy(name = NewName(name, typed = true, it.name.fault as? NewName.Fault.Hidden)) else it
    }

    /** Makes the repository of the name that is offered or typed. One that the account has already is not asked for. */
    fun make() = press<Choosing.Listed>(
        { from ->
            val name = from.offered.trim()
            when {
                !from.reach.makes -> from
                !Repositories.isName(name) -> from.copy(news = null, name = from.name.copy(fault = NewName.Fault.Refused))
                from.reach.lists(name) -> from.copy(news = null, name = after(name))
                else -> from.fresh()
            }
        },
        Said::NotDone,
    ) { from ->
        val front = fronts.get()
        became(repositories.make(from.reach.account, from.offered.trim()), front)
    }

    /** Shows the other repositories; the one chosen stays until another is. */
    fun change() = press<Using>({ Choosing.Unlisted(instead = it.with(said = null), News.Asked()) }) { list() }

    /** Leaves the one chosen in its place. What the user asked for instead of it is taken back, and comes no more by itself. */
    fun changeNot() {
        val from = pressed<Choosing> { it.instead ?: it } ?: return
        if (from.instead == null) return
        work {
            try {
                approval.now().wish?.let(approval::settled)
            } catch (failure: IOException) {
                Log.w(TAG, "that a repository is no longer asked for was not stored", failure)
                change { if (it is Using) from.with(Said.NotDone(Said.NotStored)) else it }
            }
        }
    }

    /** Goes on with the chosen repository under the account it went to, which the user was told of. */
    fun keep() = press<Using>({ if (it is Using.Moved) it.unsaid().asked() else it }, Said::NotDone) { from ->
        if (from is Using.Moved) choose(approval.account(), from.to, evenSo = true)
    }

    /** Ends the connection here at once, whatever else is being done, and waits for GitHub's word on it alone. */
    fun disconnect() {
        since = Since()
        if (connected.value?.tokens != null) current.value = Ending
        work {
            val left = connection.disconnect()
            show(Unconnected(if (left is Left.Valid) Said.StillValid(left) else Said.Disconnected))
        }
    }

    /** A page of GitHub's was opened, unless there is [noBrowser]. It is a press like another: what the user does there may mend what was said. */
    fun opened(noBrowser: Boolean = false) {
        current.update {
            when (val sent = it.unsaid()) {
                is AtGitHub -> if (noBrowser) NoBrowser else sent.copy(page = null)
                is Choosing.Uninstalled -> sent.copy(page = null)
                else -> sent
            }
        }
        if (noBrowser) noBrowser()
    }

    /** A page the user pressed for could not be opened. That is said once GitHub is not being asked, and not over a press made since. */
    fun noBrowser() = work {
        change {
            when {
                it.asks -> it
                it is Unconnected -> Unconnected(Said.NoBrowser)
                it is MustRenew -> it.copy(said = Said.NoBrowser)
                it is Choosing -> it.with(Said.NoBrowser)
                else -> it
            }
        }
    }

    fun shown() {
        came.value = false
    }

    /** One thing the user asked for, from its turn to its end. It shows nothing more once the user has disconnected. */
    private inner class Turn(private val begun: Since) {
        /** The connection this began under, which is not the one that is made after an end, nor makes one then. */
        val approval = connection.held()
        val repositories = Repositories(approval)

        val isLate: Boolean get() = since !== begun

        /** What is seen next, unless the user has disconnected. What is still waited for is as it is on the disk then. */
        fun change(to: (BackupState) -> BackupState) {
            val wish = connection.now().wish
            current.update { if (isLate) it else to(it).let { next -> if (next is Choosing) next.with(next.news, wish = wish) else next } }
        }

        fun show(state: BackupState) = change { state }

        /** Shows the connection as it is now with nothing under way, and what was [said] last. */
        fun rest(said: Said?) {
            val now = connection.now()
            change { it.at(now, said) }
        }

        /** As [rest], where it was kept from going on by [said]. Under an approval what the last press came to goes before that. */
        fun restOver(said: Said) {
            val now = connection.now()
            change { it.at(now, (it.said as? Said.Answer).takeIf { now.tokens != null } ?: said) }
        }

        /** Whether a press that was made on [from] has nothing to go by any more: the user saw it once, and it was pressed twice. */
        fun isOver(from: BackupState): Boolean = from != Reading && current.value != from

        /** Asks GitHub for what the present connection shows. */
        fun lookNow() {
            val now = connection.now()
            if (now.tokens == null) return change { if (it.isOf(now)) it else it.at(now, null) }
            change { it.at(now, it.said).asked() }
            if (now is Connection.Connected) {
                val front = fronts.get()
                val using = standing()
                change { from ->
                    val seen = if (fronts.get() == front) using else using.doubted()
                    if (from is Choosing) from.with(from.news, seen) else seen.with((from.said as? Said.NotDone)?.takeIf { it.holds() })
                }
            }
            if (current.value is Choosing) list()
        }

        /** How the chosen repository stands, as GitHub says now. */
        private fun standing(): Using {
            approval.account()
            val standing = repositories.standing()
            val before = current.value.let { if (it is Choosing) it.instead else it as? Using }
            val note = before?.note.takeIf { before?.chosen?.repository?.id == standing.chosen.repository.id }
            return when (standing) {
                is Repositories.Standing.Fit -> Using.Fit(standing.chosen, note)
                is Repositories.Standing.Refused -> standing.found?.takeIf { standing.why == Unfit.TRANSFERRED }?.let { Using.Moved(standing.chosen, it, note) }
                    ?: Using.Refused(standing.chosen, standing.why, note)
            }
        }

        /** Reads what the account shows, and takes what needs no choice: the repository that was asked for before, or the only one. */
        fun list() {
            val reach = repositories.reach()
            fun Choosing.answer() = (said as? Said.Answer)?.takeIf { it.holds(reach) }
            if (!reach.installed) return change { if (it is Choosing) Choosing.Uninstalled(reach.account.login, it.instead, it.answer()) else it }
            change {
                when (it) {
                    is Choosing.Listed -> {
                        val question = reach.repositories.firstOrNull { now -> now.id == it.question?.id && now.unfit == null }
                        it.copy(reach = reach, news = News.Asked(it.answer()), question = question)
                    }
                    is Choosing -> Choosing.Listed(reach, it.instead, it.news)
                    else -> it
                }
            }
            val front = fronts.get()
            repositories.settle(reach.account)?.let { return became(it, front) }
            // The one that was asked for and is not there may still come.
            val awaited = approval.now().wish?.account == reach.account.id
            val only = reach.repositories.singleOrNull()?.takeIf { it.unfit == null && reach.narrow == null && !reach.unread && !awaited }
            val listed = current.value as? Choosing.Listed
            if (only != null && listed != null && listed.instead == null && listed.question == null) return choose(reach.account.login, only, evenSo = false)
            change { if (it is Choosing) it.with(it.said as? Said.Answer) else it }
        }

        fun choose(account: String, found: Found, evenSo: Boolean) {
            val front = fronts.get()
            took(repositories.choose(account, found.id, evenSo), front, late = false)
        }

        /** Shows what became of a repository that was asked for, of which GitHub spoke since the screen came to the [front]th time. */
        fun became(wished: Wished, front: Int) = when (wished) {
            is Wished.Ours -> took(wished.choice, front, wished.late)
            // What the user has typed meanwhile is another name.
            is Wished.Taken -> listed {
                // The one of that name that GitHub did not show is this.
                val typed = it.name.copy(fault = it.name.fault.takeUnless { fault -> fault is NewName.Fault.Hidden })
                it.copy(news = it.said as? Said.Answer, name = if (it.hasTyped(wished.name)) typed else after(wished.name))
            }
            is Wished.NoName -> listed { it.copy(news = null, name = NewName(wished.name, typed = true, NewName.Fault.Refused)) }
            is Wished.Hidden -> listed {
                val name = if (it.hasTyped(wished.name)) it.name else after(wished.name)
                it.copy(news = null, name = name.copy(fault = NewName.Fault.Hidden(wished.name)))
            }
            is Wished.Unknown -> listed { it.copy(news = Said.MaybeMade(wished.name)) }
        }

        private fun took(choice: Choice, front: Int, late: Boolean) = when (choice) {
            is Choice.Made -> {
                val note = if (choice.backup) Note.HOLDS_BACKUP else if (late) Note.MADE_BEFORE else null
                val fit = Using.Fit(choice.chosen, note)
                change { if (fronts.get() == front) fit else fit.doubted() }
            }
            is Choice.HoldsOther -> listed { it.copy(news = null, question = choice.found) }
            is Choice.Refused -> change {
                when (it) {
                    is Choosing.Listed -> it.copy(news = Said.Refused(choice.id, choice.name, choice.why), question = null)
                    is Using -> Using.Refused(it.chosen, choice.why, it.note)
                    else -> it
                }
            }
        }

        private fun listed(to: (Choosing.Listed) -> Choosing.Listed) = change { if (it is Choosing.Listed) to(it) else it }
    }

    /**
     * A press counts where the screen offers it, and that is where nothing is under way: [to] is what is seen at once. Where that is
     * GitHub being asked, [step] does the asking, for what was pressed on.
     */
    private inline fun <reified S : BackupState> press(
        to: (S) -> BackupState,
        noinline failed: (Said.Reason) -> Said = { it },
        noinline step: Turn.(S) -> Unit = {},
    ) {
        var asks = false
        val from = pressed<S> { from -> to(from).also { asks = it.asks } } ?: return
        if (asks) work(failed) { step(from) }
    }

    /** Goes [to] what is seen at once, and says what was pressed on; null where the press does not count. */
    private inline fun <reified S : BackupState> pressed(to: (S) -> BackupState): S? {
        while (true) {
            val from = current.value as? S ?: return null
            if (from.asks) return null
            if (current.compareAndSet(from, to(from))) return from
        }
    }

    /** Runs [step] after those before it. It ends with what is seen at rest; what goes wrong is said, and ends it: only the user starts it again. */
    private fun work(failed: (Said.Reason) -> Said = { it }, step: Turn.() -> Unit) {
        val begun = since
        scope.launch {
            begun.turns.withLock {
                val turn = Turn(begun)
                if (turn.isLate) return@withLock
                try {
                    turn.step()
                } catch (failure: GitHubTrouble) {
                    turn.restOver(failed(Said.Trouble(failure)))
                } catch (failure: IOException) {
                    Log.w(TAG, "the connection was not stored", failure)
                    turn.restOver(failed(Said.NotStored))
                }
            }
        }
    }

    private companion object {
        const val TAG = "BackupModel"

        /** As long as the window is made again, when it is folded. */
        const val STAYS_MS = 5_000L

        /** As GitHub is asked for something new, what was said before is over. [Turn.change] says anew what is waited for. */
        fun Choosing.Listed.fresh(): Choosing.Listed = copy(news = News.Asked(), name = name.copy(fault = null), wish = null)

        /** Whether another name than [asked] was typed meanwhile, which is not to be written over. */
        fun Choosing.Listed.hasTyped(asked: String): Boolean = name.typed && offered.trim() != asked

        /** The name to offer where [taken] is another repository's. */
        fun after(taken: String) = NewName(Repositories.nextName(taken), fault = NewName.Fault.Taken)

        /** Whether this is a case of the connection as it is [now], while there are no tokens. */
        fun BackupState.isOf(now: Connection): Boolean = when (now) {
            Connection.None -> this is Unconnected
            is Connection.UnderWay -> this is AtGitHub || this == NoBrowser
            is Connection.MustRenew -> this is MustRenew
            is Connection.Unchosen, is Connection.Connected -> false
        }

        /** What is seen of the connection as it is [now] when nothing is under way. A choice the user has begun stays; what GitHub said of the chosen repository does not. */
        fun BackupState.at(now: Connection, said: Said?): BackupState = when (now) {
            Connection.None -> Unconnected(said.apart())
            is Connection.UnderWay -> AtGitHub(said = said as? Said.Waiting)
            is Connection.MustRenew -> MustRenew(now.chosen?.repository?.name, said.apart(), now.wish?.name)
            is Connection.Unchosen -> (said as? News).let { if (this is Choosing) with(it, instead = null) else Choosing.Unlisted(instead = null, it) }
            is Connection.Connected -> {
                val before = if (this is Choosing) instead else this as? Using
                val note = before?.note.takeIf { before?.chosen?.repository?.id == now.chosen.repository.id }
                val unasked = Using.Unknown(now.chosen, said = null, note)
                when {
                    this is Choosing && instead != null -> with(said as? News, unasked)
                    // The process before this one, or the approval, ended as the user was changing.
                    this !is Using && now.wish != null -> Choosing.Unlisted(unasked, said as? News)
                    else -> unasked.copy(said = said as? Said.InUse)
                }
            }
        }

        private fun Said?.apart(): Said.Apart? = if (this is Said.NotDone) why else this as? Said.Apart
    }
}
