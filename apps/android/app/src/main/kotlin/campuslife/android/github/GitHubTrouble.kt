package campuslife.android.github

/**
 * Why GitHub did not do what was asked. None holds a cause or a word of what was sent or answered, either of which may be a
 * token, and so none can bring one into a log or a crash report.
 */
sealed class GitHubTrouble(said: String) : Exception(said) {
    /** Whether GitHub may have done what was asked all the same: its answer did not come, or says nothing of that. */
    val mayBeDone: Boolean get() = this is Offline || this is Slow || this is NotTrusted || this is Down || this is Strange

    /** Whether it was of reaching GitHub and not of what was asked, and so is over once GitHub answers. */
    val isPassing: Boolean get() = this is Unreached || this is Offline || this is Slow || this is NotTrusted || this is Down || this is Limited

    /** There was no connection to ask over, so GitHub never heard of it. */
    class Unreached : GitHubTrouble("no connection to GitHub")

    /** The connection ended midway and no answer came, so what was asked may have been done. */
    class Offline : GitHubTrouble("the connection to GitHub ended")

    /** As [Offline], but GitHub was reached and did not answer in time. */
    class Slow : GitHubTrouble("GitHub did not answer in time")

    /** No safe connection: a clock that is wrong, or a network that puts itself between. */
    class NotTrusted : GitHubTrouble("no trusted connection to GitHub")

    /** Too many requests: none goes before [seconds] have passed. */
    class Limited(val seconds: Long) : GitHubTrouble("GitHub takes no request for $seconds s")

    /** GitHub has trouble of its own. */
    class Down(val status: Int) : GitHubTrouble("GitHub answered $status")

    /** The account, or the app on it, may not do this. */
    class Forbidden(val status: Int) : GitHubTrouble("GitHub refused with $status")

    /** There is no such thing, or this account does not see it. */
    class Missing : GitHubTrouble("GitHub answered 404")

    /** What was asked for is not taken as it is; [field] names what is wrong, and [exists] that there is one already. */
    class Invalid(val field: String?, val exists: Boolean) : GitHubTrouble("GitHub did not take it")

    /** The approval no longer holds: the user has to connect again. */
    class Ended : GitHubTrouble("the approval has ended")

    /** The phone did not store a new approval, and it was given up; [left] is what of it still holds at GitHub. Ends the connection too. */
    class NotKept(val left: GitHubConnection.Left) : GitHubTrouble("the new approval was not stored")

    /** GitHub does not take the app's own credentials: a newer version of the app has others. */
    class AppRefused : GitHubTrouble("GitHub does not take this app")

    /** The account's e-mail address is not confirmed, and GitHub gives no approval before it is. */
    class EmailUnconfirmed : GitHubTrouble("the e-mail address is not confirmed")

    /** An answer that is not what GitHub's documentation says. */
    class Strange(said: String) : GitHubTrouble(said)
}
