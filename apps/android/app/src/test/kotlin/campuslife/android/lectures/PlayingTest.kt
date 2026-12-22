package campuslife.android.lectures

import campuslife.wire.Recording
import campuslife.wire.Timeline
import campuslife.wire.TimelineEvent
import campuslife.wire.TimelineEventType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** How a recording plays, state by event, and what follows each part of it (#179 decision 4). */
class PlayingTest {
    private val asked = PlayEvent.Asked(ready = true)

    @Test
    fun `every state answers every event`() {
        val rests = Playing.Paused()
        val refused = Playing.Unplayable()
        val waits = Playing.Waiting()
        val goesOn = Playing.Waiting(goingOn = true)
        val sounds = Playing.Sounding
        val states = listOf(rests, Playing.Paused(Stop.AWAY), refused, waits, goesOn, sounds)
        val away = Playing.Paused(Stop.AWAY)
        val past = Playing.Paused(Stop.PAST_END)
        val absent = Playing.Paused(Stop.ABSENT)

        val table = listOf(
            asked to listOf(sounds, sounds, refused, sounds, sounds, sounds),
            PlayEvent.Asked(ready = false) to listOf(waits, waits, refused, waits, waits, waits),
            PlayEvent.Ready to listOf(rests, away, refused, sounds, sounds, sounds),
            PlayEvent.Held to listOf(rests, away, refused, rests, rests, rests),
            PlayEvent.Stopped(Stop.HEADPHONES) to listOf(rests, away, refused) + List(3) { Playing.Paused(Stop.HEADPHONES) },
            PlayEvent.Moved to listOf(rests, rests, refused, waits, goesOn, sounds),
            PlayEvent.PastEnd to listOf(past, past, refused, past, past, past),
            PlayEvent.Nowhere to listOf(absent, absent, Playing.Unplayable(absent = true), absent, absent, absent),
            PlayEvent.NotHere to listOf(rests, away, refused, rests, Playing.Paused(Stop.NEXT), sounds),
            PlayEvent.Failed to List(6) { refused },
            PlayEvent.Died to listOf(rests, away, refused) + List(3) { Playing.Paused(Stop.BROKE_OFF) },
        )

        assertEquals(refused, Playing.Unplayable(absent = true).after(PlayEvent.Moved))
        for ((event, then) in table) assertEquals("$event", then, states.map { it.after(event) })
    }

    /** Decided by the user alone: nothing sounds, or is awaited, until they said yes. */
    @Test
    fun `while the user is asked whether to fetch a large file it is silent, and their yes is what it goes on by`() {
        for (goingOn in listOf(false, true)) {
            val asks = Playing.Undecided(goingOn)
            assertEquals(asks, Playing.Waiting(goingOn).after(PlayEvent.Questioned))
            assertEquals(Playing.Waiting(goingOn), asks.after(PlayEvent.Agreed))
            assertEquals(asks, asks.after(PlayEvent.Ready))
            assertEquals(Playing.Paused(Stop.AWAY), asks.after(PlayEvent.Stopped(Stop.AWAY)))
        }
        for (other in listOf(Playing.Paused(Stop.AWAY), Playing.Unplayable(), Playing.Sounding)) {
            assertEquals(other, other.after(PlayEvent.Questioned))
            assertEquals(other, other.after(PlayEvent.Agreed))
        }
    }

    @Test
    fun `at the end of a part it goes on, or stops and says why`() {
        assertEquals(Playing.Waiting(goingOn = true), Playing.Sounding.after(PlayEvent.Ended(Next.Part("b"))))
        assertEquals(Playing.Paused(Stop.END), Playing.Sounding.after(PlayEvent.Ended(Next.End)))
        assertEquals(Playing.Paused(Stop.GAP), Playing.Sounding.after(PlayEvent.Ended(Next.Unknown)))
    }

    @Test
    fun `what follows a part is the next one, the end only when none is missing`() {
        val whole = recording(timeline(0, 60_000, 120_000), 0L to "a", 1L to "b", 2L to "c")
        assertEquals(listOf(Next.Part("b"), Next.Part("c"), Next.End), listOf("a", "b", "c").map(whole::next))
        assertEquals(Next.Unknown, whole.next("of another recording"))

        // The middle one was purged; and the last one.
        assertEquals(Next.Unknown, recording(timeline(0, 60_000, 120_000), 0L to "a", 2L to "c").next("a"))
        assertEquals(Next.Unknown, recording(timeline(0, 60_000, 120_000), 0L to "a", 1L to "b").next("b"))

        // Nothing counts the parts of one without a timeline.
        assertEquals(Next.End, recording(null, 0L to "a").next("a"))
    }

    @Test
    fun `a part begins where the timeline says, and the recording is as long as it says`() {
        val whole = recording(timeline(0, 60_000, 120_000), 0L to "a", 1L to "b", 2L to "c")
        assertEquals(listOf(0L, 60_000L, 120_000L), listOf("a", "b", "c").map(whole::startOf))
        assertEquals(150_000L, whole.lengthMs)
        assertEquals("a", whole.first)
        assertEquals(2L to 3L, whole.partOf("b"))

        val untold = recording(null, 0L to "a", 1L to "b")
        assertNull(untold.startOf("b"))
        assertNull(untold.lengthMs)
        assertEquals(2L to 2L, untold.partOf("b"))
        assertNull(recording(null, 0L to "a").partOf("a"))
        assertNull(recording(null).first)
    }

    private fun recording(timeline: Timeline?, vararg parts: Pair<Long, String>) = LectureRecording("capture", null, Recording(timeline, mapOf(*parts)))

    /** A recording whose parts begin at [starts], and which goes on for half a minute after the last began. */
    private fun timeline(vararg starts: Long): Timeline {
        fun event(type: TimelineEventType, ms: Long) = TimelineEvent(type, ms * 1_000_000, ms)
        return Timeline("boot", emptyList(), null, starts.map { event(TimelineEventType.SEGMENT_OPEN, it) } + event(TimelineEventType.STOP, starts.last() + 30_000))
    }
}
