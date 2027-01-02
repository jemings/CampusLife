package campuslife.android.ui

import campuslife.android.github.Chosen
import campuslife.android.github.Found
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.Reach
import campuslife.android.github.Unfit
import campuslife.android.github.Wish

/**
 * What the user is looking at on "데이터 백업" (#312). Each case holds what belongs to it alone: an answer of GitHub's is in the case of
 * the repository it is about, and that GitHub is being asked is in the case that waits for it. [partsOf] says what of it is read and
 * pressed.
 */
sealed interface BackupState {
    /** GitHub is being asked. Until it has answered no press counts but the one that ends the connection. */
    val asks: Boolean get() = false

    /** What the last thing the user did came to, where that is not how it is now. */
    val said: Said? get() = null

    /** A page to open in the browser, until [BackupModel.opened]. */
    val page: GitHubUrl? get() = null

    /** What the phone knows of a connection is not read yet. */
    data object Reading : BackupState

    data class Unconnected(override val said: Said.Apart? = null) : BackupState

    /** The user is sent to GitHub, to approve. */
    data class AtGitHub(override val page: GitHubUrl? = null, override val said: Said.Waiting? = null) : BackupState

    /** The user was to be sent to GitHub, and the phone has no browser. */
    data object NoBrowser : BackupState

    /** An approval came back, and GitHub is asked for what it gives. */
    data object Approving : BackupState {
        override val asks get() = true
    }

    /**
     * There is no approval any more; [repository] is the name of the one chosen under it, and [wished] of one that was asked for and
     * may still come.
     */
    data class MustRenew(val repository: String?, override val said: Said.Apart? = null, val wished: String? = null) : BackupState

    /** The tokens are gone from the phone, and GitHub is told so. */
    data object Ending : BackupState {
        override val asks get() = true
    }

    /**
     * The user is to choose a repository. This is where one that was asked for and may still come is waited for, and where the user
     * takes that back (D56).
     */
    sealed interface Choosing : BackupState {
        /** The one that stays until another is chosen, as it stands; null while there is none. */
        val instead: Using?
        val news: News?

        /** The repository that was asked for and may still come, as it is on the disk. */
        val wish: Wish?
        override val asks get() = news is News.Asked
        override val said: Said.Choosing?
            get() = when (val news = news) {
                is News.Asked -> news.after
                is Said.Choosing -> news
                null -> null
            } ?: awaited

        /** That there is a [wish]: so for as long as there is, and to be read beside whatever else is [said]. */
        val awaited: Said.Awaited?
            get() = wish?.let {
                val makesIt = this is Listed && reach.makes && reach.account.id == it.account
                if (makesIt) Said.NotMade(it.name) else Said.NotSeen(it.name)
            }

        /** What the account shows is not known. */
        data class Unlisted(override val instead: Using?, override val news: News?, override val wish: Wish? = null) : Choosing

        /** The app is installed nowhere for [account], and so sees no repository at all. */
        data class Uninstalled(
            val account: String,
            override val instead: Using?,
            override val news: News?,
            override val page: GitHubUrl? = null,
            override val wish: Wish? = null,
        ) : Choosing

        /** The repositories of [reach], or in their place the [question] about one that holds other things. */
        data class Listed(
            val reach: Reach,
            override val instead: Using?,
            override val news: News?,
            val name: NewName = NewName(),
            val question: Found? = null,
            override val wish: Wish? = null,
        ) : Choosing {
            /** The name a new repository would have. */
            val offered: String get() = if (name.typed) name.text else reach.free(name.text)
        }
    }

    /**
     * [chosen] is the repository the backup will go to, and no other is waited for. Each case is what GitHub says of that one since
     * the screen came to the front.
     */
    sealed interface Using : BackupState {
        val chosen: Chosen
        val note: Note?

        data class Asked(override val chosen: Chosen, override val note: Note?, override val said: Said.NotDone? = null) : Using {
            override val asks get() = true
        }

        data class Fit(override val chosen: Chosen, override val note: Note?, override val said: Said.NotDone? = null) : Using

        data class Refused(override val chosen: Chosen, val why: Unfit, override val note: Note?, override val said: Said.NotDone? = null) : Using

        /** It belongs to another account now, as [to]. */
        data class Moved(override val chosen: Chosen, val to: Found, override val note: Note?, override val said: Said.NotDone? = null) : Using

        data class Unknown(override val chosen: Chosen, override val said: Said.InUse?, override val note: Note?) : Using
    }
}

/** What stands above a choice: that GitHub is being asked, or what the last thing asked came to. */
sealed interface News {
    /** [after] is what the last press came to, which is still said. */
    data class Asked(val after: Said.Answer? = null) : News
}

/** What the last thing the user did came to. Each can be said only where it is true: [Apart], [Waiting], [Choosing] or [InUse]. */
sealed interface Said {
    /** While there is no approval. */
    sealed interface Apart : Said

    /** While the user is at GitHub to approve. */
    sealed interface Waiting : Said

    /** While a repository is being chosen. */
    sealed interface Choosing : Said

    /** While there is a chosen repository. */
    sealed interface InUse : Said

    /** What a press came to under an approval. It stays until the next press, however often the phone is folded, but no longer than it [holds]. */
    sealed interface Answer : Choosing, News

    /** The repository called [name] was asked for and may still come. */
    sealed interface Awaited : Choosing {
        val name: String
    }

    /** Why something did not come about. By itself it is why what the screen shows could not be read, and over as soon as it can. */
    sealed interface Reason : Apart, Choosing, InUse, News

    data object Declined : Apart

    data object Late : Apart

    data object Disconnected : Apart

    /** Disconnected here, and perhaps not at GitHub. */
    data class StillValid(val left: Left.Valid) : Apart

    /** What came back is not what is waited for. */
    data object NotThisOne : Waiting

    /** The repository [id], called [name] if GitHub still tells it, cannot be chosen. */
    data class Refused(val id: Long, val name: String?, val why: Unfit) : Answer

    /** GitHub did not say whether the repository of that [name] was made. */
    data class MaybeMade(val name: String) : Answer

    /** [Awaited], where the user can ask for it once more. */
    data class NotMade(override val name: String) : Awaited

    /** [Awaited], where no repository can be made or it was asked for under another account. */
    data class NotSeen(override val name: String) : Awaited

    /** What was pressed was not done. */
    data class NotDone(val why: Reason) : Answer, InUse

    data object NotStored : Reason, Waiting

    data object NoBrowser : Apart, Answer

    data class Trouble(val why: GitHubTrouble) : Reason
}

/** What stays true of the chosen repository while it is the one. */
enum class Note {
    /** A backup was in it as it was chosen. */
    HOLDS_BACKUP,

    /** The app made it, and learned only later that it had. */
    MADE_BEFORE,
}

/** The name for a new repository: [text] as it was [typed], or the first from [text] on that is free. */
data class NewName(val text: String = PROPOSED, val typed: Boolean = false, val fault: Fault? = null) {
    sealed interface Fault {
        /** The name before this one is another repository's. */
        data object Taken : Fault

        /** GitHub takes no such name. */
        data object Refused : Fault

        /** GitHub has one of that other [name] and does not show it to the app: the one that was asked for, or another. */
        data class Hidden(val name: String) : Fault
    }

    companion object {
        /** The name a new repository is offered, which the user may change. */
        const val PROPOSED = "campuslife-backup"
    }
}

/** The same choice, with other [news] above it. */
internal fun BackupState.Choosing.with(news: News?, instead: BackupState.Using? = this.instead, wish: Wish? = this.wish): BackupState.Choosing = when (this) {
    is BackupState.Choosing.Unlisted -> copy(instead = instead, news = news, wish = wish)
    is BackupState.Choosing.Uninstalled -> copy(instead = instead, news = news, wish = wish)
    is BackupState.Choosing.Listed -> copy(instead = instead, news = news, wish = wish)
}

/** The same repository, with [said] as what the last press came to. */
internal fun BackupState.Using.with(said: Said.NotDone?): BackupState.Using = when (this) {
    is BackupState.Using.Asked -> copy(said = said)
    is BackupState.Using.Fit -> copy(said = said)
    is BackupState.Using.Refused -> copy(said = said)
    is BackupState.Using.Moved -> copy(said = said)
    is BackupState.Using.Unknown -> copy(said = said)
}

/** The same, as GitHub is asked about it. What the last press came to stays. */
internal fun BackupState.asked(): BackupState = when (this) {
    is BackupState.Using -> BackupState.Using.Asked(chosen, note, said as? Said.NotDone)
    is BackupState.Choosing -> with(News.Asked(said as? Said.Answer))
    else -> this
}

/** The same, as the user presses anew: what was said before is over. */
internal fun BackupState.unsaid(): BackupState = when (this) {
    is BackupState.Using -> with(said = null)
    is BackupState.Choosing -> with(news = if (asks) News.Asked() else null)
    else -> this
}

/** Whether it is still so, now that GitHub has answered something else. */
internal fun Said.NotDone.holds(): Boolean = (why as? Said.Trouble)?.why?.isPassing != true

/** Whether it is still so, now that GitHub shows [reach]. */
internal fun Said.Answer.holds(reach: Reach): Boolean = when (this) {
    is Said.NotDone -> holds()
    is Said.Refused -> reach.repositories.none { it.id == id && it.unfit == null }
    // What is left of it is that one is waited for, which is said for itself.
    is Said.MaybeMade -> false
    Said.NoBrowser -> true
}

/** The same, without what GitHub said of the chosen repository before. */
internal fun BackupState.Using.doubted(): BackupState.Using = BackupState.Using.Unknown(chosen, said as? Said.InUse, note)
