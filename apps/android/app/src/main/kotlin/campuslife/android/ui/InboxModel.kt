package campuslife.android.ui

import campuslife.android.agenda.ItemCreate
import campuslife.android.cards.StudyCourse
import campuslife.android.data.Review
import campuslife.android.data.isTooLong
import campuslife.wire.ItemKind
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the user does on the Inbox: an Item made of a Capture, and what is typed on the way to one. */
interface InboxActions {
    /** Makes the Item typed of the Capture. */
    fun makeItem(captureId: String)

    /** Changes the Item being made of the Capture. */
    fun type(captureId: String, to: (InboxModel.Make) -> InboxModel.Make)

    /** Ends what is told of a Capture: that its last press failed. */
    fun dismissFailed(id: String)

    /** Ends what is typed on a Capture that is made into no Item any more. */
    fun forget(id: String)
}

/**
 * The Inbox tab (#64): the Inbox as [Review] shows it, and the Items made there of Captures, stored in [scope], off the main
 * thread. A Capture pressed is [pressed] until the Inbox shows it no more, or until the press stored nothing. What is typed is
 * [begun], here and not on the screen, so a Capture pressed beside it, a fold or another tab leaves it as it was (#15 decision 9).
 */
class InboxModel(private val review: Review, private val scope: CoroutineScope) : InboxActions {
    /** An Item being made of a Capture; [kind] is one of [Review.MADE_KINDS], and [course] that of an assignment, by its id. */
    data class Make(val title: String = "", val kind: String? = null, val course: String? = null) {
        /** Whether [title] is one an Item can have. */
        val titled: Boolean get() = title.isNotBlank() && !isTooLong(title)

        /** Whether it is of a course, and none is chosen. */
        val lacksCourse: Boolean get() = kind != null && course == null && ItemKind(kind) in ItemCreate.OF_COURSE

        /** Whether it is all an Item needs. */
        val isWhole: Boolean get() = titled && kind != null && !lacksCourse

        /** Without a course that is not one of [courses], as it went to the trash since it was chosen. */
        fun of(courses: List<StudyCourse>): Make = if (courses.any { it.id == course }) this else copy(course = null)
    }

    /** What the user began on the Inbox and the store has not taken, by the id of its Capture. */
    data class Begun(
        val makes: Map<String, Make> = emptyMap(),
        /** Pressed, and the store has not answered: they take no typing. */
        val storing: Set<String> = emptySet(),
        /** Those whose last press made nothing, and why. */
        val failed: Map<String, Failure> = emptyMap(),
        /** What the process before this one was [storing] as it was saved: the Inbox, once read, tells which were stored. */
        val asked: Set<String> = emptySet(),
    )

    enum class Failure {
        /** The store failed it, as on a full disk. */
        NOT_STORED,

        /** A text another app shared cannot be read now, and an Item made without it would leave it out. */
        TEXT_UNREADABLE,
    }

    private val pressedNow = MutableStateFlow<Set<String>>(emptySet())
    private val beginning = MutableStateFlow(Begun())

    val begun: StateFlow<Begun> = beginning.asStateFlow()

    /** The Inbox, null until it is first read; followed only while a screen or the tab's badge shows it. */
    val shown: StateFlow<Review.Shown?> = review.observe()
        .onEach { now ->
            pressedNow.update { pressed -> pressed.filterTo(HashSet(), now::takes) }
            beginning.update { it.over(now) }
        }
        .stateIn<Review.Shown?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** How many of the Inbox wait on the user: the tab's badge (decision 11). A Suggestion takes no decision here. */
    val awaiting: StateFlow<Int> = shown.map { it?.captures?.size ?: 0 }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), 0)

    /** The Captures pressed: they take no other press. */
    val pressed: StateFlow<Set<String>> = pressedNow.asStateFlow()

    /** The text of the original [sha256] of a Capture; throws an IOException when it cannot be read. */
    fun textOf(sha256: String): String = review.textOf(sha256)

    /** Stores what is typed as it is pressed, which the screen may not have drawn yet. */
    override fun makeItem(captureId: String) {
        pressedNow.update { it + captureId }
        val held = beginning.getAndUpdate { it.copy(storing = it.storing + captureId, failed = it.failed - captureId) }
        scope.launch {
            var taken = false
            var why = Failure.NOT_STORED
            val stored = written {
                val make = held.makes[captureId]
                val kind = make?.kind
                try {
                    taken = kind != null && make.isWhole && review.makeItem(captureId, make.title.trim(), ItemKind(kind), make.course) != null
                } catch (unread: IOException) {
                    why = Failure.TEXT_UNREADABLE
                    throw unread
                }
            } == Written.STORED
            if (!taken) pressedNow.update { it - captureId }
            beginning.update { now ->
                val after = now.copy(storing = now.storing - captureId)
                if (taken) after.without(captureId) else if (stored) after else after.copy(failed = now.failed + (captureId to why))
            }
        }
    }

    override fun type(captureId: String, to: (Make) -> Make) = beginning.update { now ->
        if (captureId in now.storing) return@update now
        val made = to(now.makes[captureId] ?: Make())
        now.copy(makes = if (made == Make()) now.makes - captureId else now.makes + (captureId to made))
    }

    override fun dismissFailed(id: String) = beginning.update { it.copy(failed = it.failed - id) }

    override fun forget(id: String) = beginning.update { it.without(id) }

    /** Ends what is typed on the Captures that have nothing of theirs here any more: it may be their words. */
    fun forgetGone() {
        val gone = beginning.value.run { makes.keys + failed.keys + asked }.filterNot(review::hasWords)
        beginning.update { gone.fold(it) { begun, id -> begun.without(id) } }
    }

    /**
     * Takes up what a process the system killed had begun, as the screen saved it. Only a process that begins is given one:
     * what a process that goes on once saved may have been stored since.
     */
    fun restore(saved: Begun) {
        beginning.value = shown.value?.let { saved.over(it) } ?: saved
    }

    private fun Begun.without(id: String) = copy(makes = makes - id, failed = failed - id, asked = asked - id)

    /**
     * What is still begun over the Inbox [now] shows. What was asked of the store before the process went was stored, and ends
     * untold, when its Capture is here and waits no more; else it is as it was typed, to go on with or to be told of.
     */
    private fun Begun.over(now: Review.Shown): Begun = asked.fold(this) { begun, id ->
        if (now.holds(id) && !now.takes(id)) begun.without(id) else begun.copy(asked = begun.asked - id)
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L
    }
}
