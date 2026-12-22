package campuslife.android.lectures

import campuslife.wire.Jump
import campuslife.wire.segmentStarts

/** Why the sound stopped, or did not begin, when it is not that the user stopped it. */
enum class Stop {
    /** This phone records: what it played would be in the recording. */
    RECORDING,

    /** A call or another app has the sound now. */
    OTHER_SOUND,

    /** The headphones came out: what follows would sound aloud. */
    HEADPHONES,

    /** The screen went from what plays: it does not sound with nothing there to stop it. */
    AWAY,

    /** It played to its end. */
    END,

    /** The part of the recording that follows is not among the rows here. */
    GAP,

    /** The part that follows is known, and its file did not come. */
    NEXT,

    /** The time asked for is past the end of the file. */
    PAST_END,

    /** The place the user went to is in no part of the recording here. */
    ABSENT,

    /** What the phone plays with broke off, and not for the file. */
    BROKE_OFF,
}

/**
 * How the recording open on "강의" stands (#179 decision 4); where in it is OpenMaterial's [Place.Time]. Only [after]
 * changes it. A process that begins again, or a recording opened while the phone records, begins [Paused]. In all but
 * [Silent] the phone's sound is taken, so what stops one that sounds stops one still awaited too.
 */
sealed interface Playing {
    sealed interface Silent : Playing

    /** Silent until the user asks; [why] is null when the user stopped it, or nothing was asked yet. */
    data class Paused(val why: Stop? = null) : Silent

    /**
     * The phone did not play the file and will not, whoever asks: only another one in its place sounds. [absent] when the
     * user went from it to a place of the recording that no part here has.
     */
    data class Unplayable(val absent: Boolean = false) : Silent

    /**
     * Asked for, and the user is asked in turn whether to fetch a file so large. It waits for them and not for the file, so
     * the phone's sound is not held meanwhile; [goingOn] as in [Waiting].
     */
    data class Undecided(val goingOn: Boolean = false) : Silent

    /** Asked for, and its file is not ready; [goingOn] when it is the part after one that played. */
    data class Waiting(val goingOn: Boolean = false) : Playing

    data object Sounding : Playing
}

/** What follows a part of a recording that played to its end. */
sealed interface Next {
    data class Part(val blob: String) : Next

    data object End : Next

    /** What is here does not tell: a part between was purged, or its row did not come yet. */
    data object Unknown : Next
}

sealed interface PlayEvent {
    /** The user asked for sound: its file is [ready] or not. */
    data class Asked(val ready: Boolean) : PlayEvent

    /** The file is large, and the user is asked whether to fetch it. */
    data object Questioned : PlayEvent

    /** The user said yes to that. */
    data object Agreed : PlayEvent

    /** The file came and was opened. */
    data object Ready : PlayEvent

    /** The user stopped it. */
    data object Held : PlayEvent

    data class Stopped(val why: Stop) : PlayEvent

    /** The file played to its end. */
    data class Ended(val next: Next) : PlayEvent

    /** The user went to another place in the file. */
    data object Moved : PlayEvent

    /** The place asked for is past the end of the file. */
    data object PastEnd : PlayEvent

    /** The user went to a place of the recording that no part here has. */
    data object Nowhere : PlayEvent

    /** The file did not come. */
    data object NotHere : PlayEvent

    /** The file is none that the phone plays. */
    data object Failed : PlayEvent

    /** What the phone plays with died, and not for the file: opened anew it plays. */
    data object Died : PlayEvent
}

/** How it stands once [event] happened. Nothing but the user's asking takes it out of [Playing.Silent]. */
fun Playing.after(event: PlayEvent): Playing = if (this is Playing.Unplayable) stays(event) else when (event) {
    is PlayEvent.Asked -> if (event.ready) Playing.Sounding else Playing.Waiting()
    PlayEvent.Questioned -> if (this is Playing.Waiting) Playing.Undecided(goingOn) else this
    PlayEvent.Agreed -> if (this is Playing.Undecided) Playing.Waiting(goingOn) else this
    PlayEvent.Ready -> if (this is Playing.Waiting) Playing.Sounding else this
    PlayEvent.Held -> if (this is Playing.Paused) this else Playing.Paused()
    is PlayEvent.Stopped -> if (this is Playing.Paused) this else Playing.Paused(event.why)
    is PlayEvent.Ended -> when (event.next) {
        is Next.Part -> Playing.Waiting(goingOn = true)
        Next.End -> Playing.Paused(Stop.END)
        Next.Unknown -> Playing.Paused(Stop.GAP)
    }
    PlayEvent.Moved -> if (this is Playing.Paused) Playing.Paused() else this
    PlayEvent.PastEnd -> Playing.Paused(Stop.PAST_END)
    PlayEvent.Nowhere -> Playing.Paused(Stop.ABSENT)
    PlayEvent.NotHere -> if (this is Playing.Waiting) Playing.Paused(if (goingOn) Stop.NEXT else null) else this
    PlayEvent.Failed -> Playing.Unplayable()
    // One that rests has nothing to be told: it plays when asked.
    PlayEvent.Died -> if (this is Playing.Silent) this else Playing.Paused(Stop.BROKE_OFF)
}

private fun Playing.Unplayable.stays(event: PlayEvent): Playing = when (event) {
    PlayEvent.Nowhere -> Playing.Unplayable(absent = true)
    PlayEvent.Moved -> Playing.Unplayable()
    else -> this
}

/** Where [ms] of the recording is; null when no part here has it (Recording.place). */
fun LectureRecording.place(ms: Long): Jump.Media? = recording.place(ms)

/** The seq of the part [blob]; null when it is none of this recording. */
private fun LectureRecording.seqOf(blob: String): Long? = recording.segments.entries.firstOrNull { it.value == blob }?.key

fun LectureRecording.holds(blob: String): Boolean = seqOf(blob) != null

/** The first part here. */
val LectureRecording.first: String? get() = recording.segments.minByOrNull { it.key }?.value

/** Where each part begins on the recording; null when its timeline does not tell, and then each part has a clock of its own. */
private fun LectureRecording.starts(): List<Long>? =
    recording.segments.keys.maxOrNull()?.let { last -> recording.timeline?.segmentStarts(last + 1) }

/** Where the part [blob] begins on the recording; null when nothing here tells. */
fun LectureRecording.startOf(blob: String): Long? = seqOf(blob)?.let { seq -> starts()?.getOrNull(seq.toInt()) }

/** How long the recording is; null when nothing here tells. */
val LectureRecording.lengthMs: Long? get() = if (starts() == null) null else recording.timeline?.events?.maxOfOrNull { it.mediaPosMs }

/** Which part [blob] is of how many, from 1; null for the only one. */
fun LectureRecording.partOf(blob: String): Pair<Long, Long>? {
    val seq = seqOf(blob) ?: return null
    val last = recording.segments.keys.max()
    return if (last == 0L) null else seq + 1 to last + 1
}

/**
 * What follows [blob] (#179 decision 4): the part of the next seq. The last one here is the end unless the timeline
 * counts another number of parts, as after a purge of the last.
 */
fun LectureRecording.next(blob: String): Next {
    val seq = seqOf(blob) ?: return Next.Unknown
    recording.segments[seq + 1]?.let { return Next.Part(it) }
    val last = seq == recording.segments.keys.max()
    return if (last && (recording.timeline == null || starts() != null)) Next.End else Next.Unknown
}
