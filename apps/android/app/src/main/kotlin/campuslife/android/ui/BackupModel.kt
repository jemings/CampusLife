package campuslife.android.ui

import android.util.Log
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
import campuslife.android.github.Repositories.Standing
import campuslife.android.github.Unfit
import campuslife.android.github.tokens
import java.io.IOException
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
 * off the main thread in the app, one thing after another.
 */
class BackupModel(private val connection: GitHubConnection, private val repositories: Repositories, private val scope: CoroutineScope) {
    /** What the last thing done came to, for the user. */
    sealed interface Said {
        enum class Done : Said { DECLINED, LATE, NOT_THIS_ONE, NOT_STORED, NO_BROWSER, HOLDS_BACKUP, DISCONNECTED, NAME_TAKEN, NAME_REFUSED, MAYBE_MADE }

        data class Trouble(val why: GitHubTrouble) : Said

        data class Refused(val name: String?, val why: Unfit) : Said

        /** Disconnected here, and not at GitHub. */
        data class StillValid(val left: Left.Valid) : Said
    }

    data class State(
        val busy: Boolean = false,
        val said: Said? = null,
        /** What the account shows, once asked. */
        val reach: Reach? = null,
        /** Why the chosen repository cannot take a backup now. */
        val unfit: Unfit? = null,
        /** The repository that holds other things, and was not chosen yet. */
        val asks: Found? = null,
        /** The user looks for another repository than the one chosen. */
        val changing: Boolean = false,
        /** The name typed for a new repository. */
        val name: String = PROPOSED,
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
    private val asked = AtomicInteger()

    /** The screen came to the front: after a page of GitHub's, what it shows may have changed. */
    fun look() {
        if (current.value.busy) return
        work {
            val before = current.value.said
            lookNow()
            // What went wrong before is over once GitHub answers, and without a connection it was not asked.
            if (before is Said.Trouble && connection.now().tokens != null && current.value.said === before) said(null)
        }
    }

    /** A press on "GitHub 연결", and on "다시 연결". */
    fun connect() = work {
        // The approval can have come back just before the press.
        if (connection.now().tokens != null) return@work
        said(null)
        val page = connection.begin()
        current.update { it.copy(open = page) }
    }

    /** The browser came back with [address], which anybody can have sent. */
    fun returned(address: String) {
        current.update { it.copy(arrived = true) }
        work {
            when (connection.returned(address)) {
                Returned.APPROVED -> {
                    current.update { it.copy(said = null, reach = null) }
                    repositories.recheckAccount()
                    lookNow()
                    // With the app installed nowhere there is nothing to choose from: the next page is the one that installs it.
                    if (current.value.reach?.installed == false) open(GitHubConnection.INSTALL)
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
    fun chooseEvenSo() = work { current.value.asks?.let { choose(it, evenSo = true) } }

    fun chooseNone() = current.update { it.copy(asks = null) }

    fun rename(name: String) = current.update { it.copy(name = name) }

    /** Makes the repository of the name typed. */
    fun make() = work {
        said(null)
        val name = current.value.name.trim()
        val account = current.value.reach?.account ?: return@work
        if (!Repositories.isName(name)) return@work said(Said.Done.NAME_REFUSED)
        try {
            take(repositories.make(account, name))
        } catch (failure: GitHubTrouble.Invalid) {
            current.update { if (failure.exists) it.copy(said = Said.Done.NAME_TAKEN, name = nextName(name)) else it.copy(said = Said.Done.NAME_REFUSED) }
        } catch (failure: GitHubTrouble) {
            if (!mayBeDone(failure)) throw failure
            // It may be there, so the list is asked for and not a second repository.
            Log.w(TAG, "whether the repository was made is not known", failure)
            said(Said.Done.MAYBE_MADE)
            current.update { it.copy(reach = repositories.reach()) }
        }
    }

    /** Shows the other repositories; the one chosen stays until another is. */
    fun change() = work {
        current.update { it.copy(said = null, changing = true, reach = null) }
        current.update { it.copy(reach = repositories.reach()) }
    }

    fun changeNot() = current.update { it.copy(changing = false, asks = null, said = null) }

    fun disconnect() = work {
        val left = connection.disconnect()
        current.value = State(said = if (left is Left.Valid) Said.StillValid(left) else Said.Done.DISCONNECTED)
    }

    /** Opens a page of GitHub's. */
    fun open(page: GitHubUrl) = current.update { it.copy(open = page) }

    /** The page was opened, unless there is [noBrowser]. */
    fun opened(noBrowser: Boolean = false) = current.update { it.copy(open = null, said = if (noBrowser) Said.Done.NO_BROWSER else it.said) }

    fun shown() = current.update { it.copy(arrived = false) }

    private fun lookNow() {
        when (connection.now()) {
            is Connection.Unchosen -> {
                val reach = repositories.reach()
                current.update { it.copy(reach = reach) }
                val only = reach.repositories.singleOrNull()
                if (only != null && only.unfit == null && reach.narrow == null && current.value.asks == null) choose(only, evenSo = false)
            }
            is Connection.Connected -> {
                val standing = repositories.standing()
                current.update { it.copy(unfit = (standing as? Standing.Refused)?.why) }
                if (current.value.changing) current.update { it.copy(reach = repositories.reach()) }
            }
            Connection.None, is Connection.UnderWay, is Connection.MustRenew -> Unit
        }
    }

    private fun choose(found: Found, evenSo: Boolean) {
        said(null)
        val account = current.value.reach?.account ?: return
        take(repositories.choose(account, found.id, evenSo))
    }

    private fun take(choice: Choice) = when (choice) {
        is Choice.Made -> current.update {
            it.copy(said = if (choice.backup) Said.Done.HOLDS_BACKUP else null, asks = null, changing = false, unfit = null, reach = null, name = PROPOSED)
        }
        is Choice.HoldsOther -> current.update { it.copy(asks = choice.found) }
        is Choice.Refused -> current.update { it.copy(said = Said.Refused(choice.name, choice.why), asks = null) }
    }

    private fun said(what: Said?) = current.update { it.copy(said = what) }

    /** Runs [step] after those before it. What goes wrong is said, and ends it: only the user starts it again. */
    private fun work(step: () -> Unit) {
        asked.incrementAndGet()
        current.update { it.copy(busy = true) }
        scope.launch {
            inTurn.withLock {
                try {
                    step()
                } catch (failure: GitHubTrouble) {
                    said(Said.Trouble(failure))
                } catch (failure: IOException) {
                    Log.w(TAG, "the connection was not stored", failure)
                    said(Said.Done.NOT_STORED)
                } finally {
                    val left = asked.decrementAndGet()
                    current.update { it.copy(busy = left > 0) }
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
            failure is GitHubTrouble.Offline || failure is GitHubTrouble.Slow || failure is GitHubTrouble.Down || failure is GitHubTrouble.Strange
    }
}
