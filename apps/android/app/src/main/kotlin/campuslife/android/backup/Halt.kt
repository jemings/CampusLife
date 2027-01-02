package campuslife.android.backup

import campuslife.owner.Question

/** Why the last try made no backup. The one before is whole in every case. */
sealed interface Halt {
    /** The user is asked about [commit], and the answer holds for that one alone. */
    data class Asks(val question: Question, val commit: String) : Halt

    /** The repository may not be written to. */
    data class Unfit(val why: campuslife.android.github.Unfit) : Halt

    /** Somebody has to do something; a later try looks whether it was done. */
    enum class Stopped : Halt {
        /** A newer app goes on with this backup. */
        NEWER_FORMAT,

        /** What GitHub made was not what was sent, twice. */
        MADE_OTHERWISE,

        /** The branch takes no commit of ours, as its rules can say. */
        BRANCH_REFUSES,

        /** There is a file where the app's folder is to be. */
        IN_THE_WAY,

        /** The rows here are not whole. */
        UNSOUND,

        /** GitHub does not let the app do this. */
        FORBIDDEN,

        /** The app went wrong. */
        FAILED,
    }

    /** It is tried again by itself. */
    enum class Passing : Halt {
        /** It was stopped in the middle, or its process was: what every try has come to until it says something else. */
        INTERRUPTED,
        UNREACHED,
        CUT_OFF,
        NOT_TRUSTED,
        LIMITED,
        DOWN,
        STRANGE,
        BUSY,
    }
}

/** Whether the next backup comes by itself, with nobody having to do something before. */
val Halt?.isPassing: Boolean get() = this == null || this is Halt.Passing
