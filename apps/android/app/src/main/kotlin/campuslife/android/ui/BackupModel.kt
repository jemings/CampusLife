package campuslife.android.ui

import android.util.Log
import campuslife.android.github.ComingBack
import campuslife.android.github.Connection
import campuslife.android.github.Found
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubConnection.Returned
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.Reach
import campuslife.android.github.Repositories
import campuslife.android.github.Repositories.Choice
import campuslife.android.github.Unfit
import campuslife.android.github.chosen
import campuslife.android.github.tokens
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * "데이터 백업" (#312): connecting GitHub, choosing the repository and ending it. Nothing is backed up yet. GitHub is asked only for
 * a press, or as the screen comes to the front while there is a connection; nothing repeats by itself. The work runs in [scope],
 * off the main thread in the app, one thing after another; only [disconnect] waits for none of it.
 */
class BackupModel(private val connection: GitHubConnection, private val repositories: Repositories, private val scope: CoroutineScope) {
    /** What the last thing done came to, for the user. */
    sealed interface Said {
        enum class Done : Said {
            DECLINED, LATE, NOT_THIS_ONE, NOT_STORED, NO_BROWSER, HOLDS_BACKUP, DISCONNECTED,
            NAME_TAKEN, NAME_REFUSED, ALREADY_THERE, MAYBE_MADE, MADE_AFTER_ALL,
        }

        data class Trouble(val why: GitHubTrouble) : Said

        data class Refused(val name: String?, val why: Unfit) : Said

        /** Disconnected here, and perhaps not at GitHub. */
        data class StillValid(val left: Left.Valid) : Said
    }

    /** What GitHub says of the chosen repository since the screen came to the front. */
    sealed interface Standing {
        data object Unknown : Standing

        data object Fit : Standing

        data class Refused(val why: Unfit, val found: Found?) : Standing

        /** GitHub was asked and did not say. */
        data object NotTold : Standing
    }

    data class State(
        val busy: Boolean = false,
        /** GitHub is being asked something. */
        val asking: Boolean = false,
        /** An approval came back, and GitHub is asked for what it gives. */
        val approving: Boolean = false,
        /** The connection is being ended. */
        val ending: Boolean = false,
        val said: Said? = null,
        /** What the account shows, once asked. */
        val reach: Reach? = null,
        val standing: Standing = Standing.Unknown,
        /** The repository that holds other things, and was not chosen yet. */
        val asks: Found? = null,
        /** The user looks for another repository than the one chosen. */
        val changing: Boolean = false,
        /** The name typed for a new repository. */
        val name: String = PROPOSED,
        /** The name of a repository that was asked for, and may have been made or not. */
        val maybeMade: String? = null,
        /** A page to open in the browser, until [opened]. */
        val open: GitHubUrl? = null,
        /** The browser came back, and the screen is to show, until [shown]. */
        val arrived: Boolean = false,
    )

    /** Null until it is read. */
    val connected: StateFlow<Connection?> = connection.state

    private val current = MutableStateFlow(State())
    val state: StateFlow<State> = current.asStateFlow()

    private val inTurn = Mutex()

    /** What was asked for since the last [disconnect]; what an older [Turn] finds is no longer told. */
    @Volatile
    private var since = Since()

    private class Since {
        val left = AtomicInteger()
        val lookWaits = AtomicBoolean()
    }

    /** Counts the times the screen came to the front or left it: an answer to a question from before is no longer shown as how it is now. */
    private val fronts = AtomicInteger()

    /** The screen came to the front: after a page of GitHub's, what it shows may have changed. */
    fun look() {
        unseen()
        val since = since
        if (since.lookWaits.getAndSet(true)) return
        work {
            since.lookWaits.set(false)
            val before = state.value.said
            lookNow()
            // What went wrong before is over once GitHub answers, and without a connection it was not asked.
            if (before is Said.Trouble && connection.now().tokens != null && state.value.said === before) said(null)
        }
    }

    /** The screen left the front. */
    fun unseen() {
        fronts.incrementAndGet()
        current.update { it.copy(standing = Standing.Unknown) }
    }

    /** A press on "GitHub 연결", and on "다시 연결". */
    fun connect() = work {
        // The approval can have come back just before the press.
        if (connection.now().tokens != null) return@work
        said(null)
        val page = connection.begin()
        change { it.copy(open = page) }
    }

    /** The browser came back with [address], which anybody can have sent. */
    fun returned(address: String) {
        current.update { it.copy(arrived = true) }
        work {
            val approves = connection.now() is Connection.UnderWay && ComingBack.of(address) is ComingBack.Approved
            change { it.copy(asking = approves, approving = approves) }
            val returned = connection.returned(address)
            change { it.copy(asking = false, approving = false) }
            when (returned) {
                Returned.APPROVED -> {
                    change { it.copy(said = null, reach = null) }
                    lookNow()
                    // With the app installed nowhere there is nothing to choose from: the next page is the one that installs it.
                    if (state.value.reach?.installed == false) change { it.copy(open = GitHubConnection.INSTALL) }
                }
                Returned.DECLINED -> said(Said.Done.DECLINED)
                Returned.LATE -> said(Said.Done.LATE)
                Returned.NOT_OURS -> if (connection.now() is Connection.UnderWay) said(Said.Done.NOT_THIS_ONE) else lookNow()
            }
        }
    }

    fun cancel() = work {
        connection.cancel()
        said(null)
    }

    fun choose(found: Found) = work { choose(found, evenSo = false) }

    /** The repository that holds other things is chosen all the same. */
    fun chooseEvenSo() = work { state.value.asks?.let { choose(it, evenSo = true) } }

    fun chooseNone() = current.update { it.copy(asks = null) }

    fun rename(name: String) = current.update { it.copy(name = name) }

    /** Makes the repository of the name typed, unless one that was asked for before is there after all. */
    fun make() = work {
        val name = state.value.name.trim()
        if (!Repositories.isName(name)) return@work said(Said.Done.NAME_REFUSED)
        said(null)
        if (state.value.maybeMade != null && !knowsItWasNotMade()) return@work
        val account = state.value.reach?.account ?: readReach().account
        change { it.copy(asking = true, maybeMade = name) }
        val made = try {
            repositories.make(account, name)
        } catch (failure: GitHubTrouble) {
            return@work notMade(name, failure)
        }
        change { it.copy(maybeMade = null) }
        take(made)
    }

    /** Shows the other repositories; the one chosen stays until another is. */
    fun change() = work {
        change { it.copy(said = null, changing = true, reach = null) }
        readReach()
    }

    fun changeNot() = current.update { it.copy(changing = false, asks = null, said = null) }

    /** Ends the connection here at once, whatever else is being done, and waits for GitHub's word on it alone. */
    fun disconnect() {
        val now = Since().also { since = it }
        current.value = State(busy = true, ending = true, asking = connected.value?.tokens != null)
        scope.launch {
            val said = try {
                when (val left = connection.disconnect()) {
                    is Left.Valid -> Said.StillValid(left)
                    Left.Nothing -> Said.Done.DISCONNECTED
                }
            } catch (failure: IOException) {
                Log.w(TAG, "the connection was not deleted", failure)
                Said.Done.NOT_STORED
            }
            if (since === now) current.update { State(said = said, busy = now.left.get() > 0, arrived = it.arrived) }
        }
    }

    /** Opens a page of GitHub's. */
    fun open(page: GitHubUrl) = current.update { it.copy(open = page) }

    /** The page was opened, unless there is [noBrowser]. */
    fun opened(noBrowser: Boolean = false) = current.update { it.copy(open = null, said = if (noBrowser) Said.Done.NO_BROWSER else it.said) }

    fun shown() = current.update { it.copy(arrived = false) }

    /** One thing the user asked for, from its turn to its end. It tells nothing more once the user has disconnected. */
    private inner class Turn(private val begun: Since) {
        fun change(to: (State) -> State) = current.update { if (since === begun) to(it) else it }

        fun said(what: Said?) = change { it.copy(said = what) }

        fun lookNow() {
            val now = connection.now()
            if (now.tokens == null) return
            change { it.copy(asking = true) }
            if (now is Connection.Unchosen) {
                val reach = readReach()
                val settled = settled(reach)
                val only = reach.repositories.singleOrNull()
                val alone = settled && reach.narrow == null && !reach.unread
                if (only != null && only.unfit == null && alone && state.value.asks == null) choose(only, evenSo = false)
            } else {
                readStanding()
                connection.account()
                if (state.value.changing) settled(readReach())
            }
        }

        private fun readStanding() {
            val front = fronts.get()
            val found = when (val standing = repositories.standing()) {
                is Repositories.Standing.Fit -> Standing.Fit
                is Repositories.Standing.Refused -> Standing.Refused(standing.why, standing.found)
            }
            stands(found, front)
        }

        private fun stands(standing: Standing, front: Int) = change { if (fronts.get() == front) it.copy(standing = standing) else it }

        /** Reads what the account shows, and so perhaps what became of a repository that was asked for. */
        fun readReach(): Reach {
            change { it.copy(asking = true) }
            val reach = repositories.reach()
            change {
                val there = it.maybeMade != null && reach.lists(it.maybeMade)
                if (there) it.copy(reach = reach, maybeMade = null, asks = null, said = Said.Done.MADE_AFTER_ALL) else it.copy(reach = reach)
            }
            return reach
        }

        /** Settles whether a repository asked for before was made, which [reach] did not list. False if it is there and no list shows it yet. */
        fun settled(reach: Reach): Boolean {
            val before = state.value.maybeMade ?: return true
            val there = repositories.isThere(reach.account, before)
            change {
                when {
                    there -> it.copy(maybeMade = null, asks = null, said = Said.Done.MADE_AFTER_ALL)
                    it.said == Said.Done.MAYBE_MADE -> it.copy(maybeMade = null, said = null)
                    else -> it.copy(maybeMade = null)
                }
            }
            return !there
        }

        /** Whether it is sure now that the repository asked for before was not made. If it was, or GitHub does not say, the user is told. */
        fun knowsItWasNotMade(): Boolean {
            try {
                val reach = readReach()
                return state.value.maybeMade != null && settled(reach)
            } catch (failure: GitHubTrouble) {
                if (connection.now().tokens == null) throw failure
                Log.w(TAG, "whether the repository was made is still not known", failure)
                said(Said.Done.MAYBE_MADE)
                return false
            }
        }

        fun notMade(name: String, failure: GitHubTrouble) {
            if (mayBeDone(failure)) {
                Log.w(TAG, "whether the repository was made is not known", failure)
                said(Said.Done.MAYBE_MADE)
                // It may be there, so it is looked for, and not made again.
                try {
                    readReach()
                } catch (again: GitHubTrouble) {
                    if (connection.now().tokens == null) throw again
                    Log.w(TAG, "nor do the repositories say so", again)
                }
                return
            }
            change { it.copy(maybeMade = null) }
            if (failure !is GitHubTrouble.Invalid || !failure.exists && failure.field != "name") throw failure
            when {
                !failure.exists -> said(Said.Done.NAME_REFUSED)
                readReach().lists(name) -> change { it.copy(said = Said.Done.ALREADY_THERE, asks = null) }
                else -> change { it.copy(said = Said.Done.NAME_TAKEN, name = nextName(name)) }
            }
        }

        fun choose(found: Found, evenSo: Boolean) {
            change { it.copy(said = null, asking = true) }
            val front = fronts.get()
            val account = state.value.reach?.account ?: connection.account()
            val choice = repositories.choose(account, found.id, evenSo)
            take(choice)
            if (choice is Choice.Made) stands(Standing.Fit, front)
        }

        fun take(choice: Choice) = when (choice) {
            is Choice.Made -> change {
                it.copy(said = if (choice.backup) Said.Done.HOLDS_BACKUP else null, asks = null, changing = false, reach = null, name = PROPOSED)
            }
            is Choice.HoldsOther -> change { it.copy(asks = choice.found) }
            is Choice.Refused -> change { it.copy(said = Said.Refused(choice.name, choice.why), asks = null) }
        }
    }

    /** Runs [step] after those before it. What goes wrong is said, and ends it: only the user starts it again. */
    private fun work(step: Turn.() -> Unit) {
        val begun = since
        val turn = Turn(begun)
        begun.left.incrementAndGet()
        turn.change { it.copy(busy = true) }
        scope.launch {
            inTurn.withLock {
                try {
                    if (begun === since) turn.step()
                } catch (failure: GitHubTrouble) {
                    // It is not known any more how the repository stands.
                    turn.change { it.copy(said = Said.Trouble(failure), standing = Standing.NotTold) }
                } catch (failure: IOException) {
                    Log.w(TAG, "the connection was not stored", failure)
                    turn.said(Said.Done.NOT_STORED)
                } finally {
                    val left = begun.left.decrementAndGet()
                    turn.change { it.copy(busy = left > 0, asking = false, approving = false) }
                }
            }
        }
    }

    companion object {
        private const val TAG = "BackupModel"

        /** The name a new repository is offered, which the user may change. */
        const val PROPOSED = "campuslife-backup"

        /** Where a new repository is made on GitHub's own page, for who has none to show the app. */
        val MAKE_AT_GITHUB: GitHubUrl = GitHubUrl.web("/new?name=$PROPOSED&visibility=private&owner=@me")

        /** Where the user ends the approval at GitHub. */
        val APPROVALS: GitHubUrl = GitHubUrl.web("/settings/apps/authorizations")

        private val COUNTED = Regex("(.*)-([2-9]|[1-9][0-9]{1,3})")

        internal fun nextName(name: String): String =
            COUNTED.matchEntire(name)?.destructured?.let { (stem, count) -> "$stem-${count.toInt() + 1}" } ?: "$name-2"

        private fun mayBeDone(failure: GitHubTrouble): Boolean =
            failure is GitHubTrouble.Offline || failure is GitHubTrouble.Slow || failure is GitHubTrouble.NotTrusted ||
                failure is GitHubTrouble.Down || failure is GitHubTrouble.Strange
    }
}
