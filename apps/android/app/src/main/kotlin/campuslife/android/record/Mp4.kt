package campuslife.android.record

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Whether [file], an MPEG-4 file a recorder may not have finished, holds any of what it recorded: a byte in its mdat box, whose
 * size is written only at the end. A file that is not built as one, or cannot be read, is said to hold some.
 */
internal fun holdsRecorded(file: File): Boolean = try {
    RandomAccessFile(file, "r").use(::holdsRecorded)
} catch (_: IOException) {
    true
}

private fun holdsRecorded(from: RandomAccessFile): Boolean {
    val length = from.length()
    var at = 0L
    while (at < length) {
        val head = headAt(from, at)
        if (head.type == MDAT) return length > head.body
        if (head.size < HEADER) return true
        at += head.size
    }
    return at != length
}

/**
 * Whether [file], an MPEG-4 file, is one to hear and not to see: of the tracks in its moov box one says it is sound, and each other
 * that it is something that goes with sound. False where that is not told, by one track or by all, as in a file cut before them or
 * built otherwise, which is read no further than [MOST_BOXES] go.
 */
internal fun isSoundAlone(file: File): Boolean = try {
    RandomAccessFile(file, "r").use { from ->
        val kinds = Boxes(from).kinds()
        SOUND in kinds && kinds.all { it in WITH_SOUND }
    }
} catch (_: IOException) {
    false
}

private class Boxes(private val from: RandomAccessFile) {
    private var read = 0

    private class Box(val type: Int, val body: Long, val end: Long)

    /** What each track says it is; null for one that does not say. */
    fun kinds(): Set<Int?> {
        val moov = within(0, from.length()).first(MOOV) ?: return emptySet()
        return within(moov.body, moov.end).filter { it.type == TRAK }.map(::kindOf).toSet()
    }

    private fun kindOf(track: Box): Int? {
        val media = within(track.body, track.end).first(MDIA) ?: return null
        val told = within(media.body, media.end).first(HDLR) ?: return null
        if (told.end - told.body < HANDLER + Int.SIZE_BYTES) return null
        from.seek(told.body + HANDLER)
        return from.readInt()
    }

    private fun Sequence<Box>.first(type: Int): Box? = firstOrNull { it.type == type }

    /** The boxes one after the other from [start] to [end], as far as they are asked for; one that is not within them throws. */
    private fun within(start: Long, end: Long): Sequence<Box> = sequence {
        var at = start
        while (at < end) {
            if (++read > MOST_BOXES) throw IOException("more boxes than a recording has")
            val head = headAt(from, at)
            val size = if (head.size == TO_THE_END) end - at else head.size
            if (size < head.body - at || size > end - at) throw IOException("a box at $at is not within the one it is in")
            yield(Box(head.type, head.body, at + size))
            at += size
        }
    }
}

/** How a box begins: the [size] it says it has, and where its [body] is. */
private class Head(val type: Int, val size: Long, val body: Long)

private fun headAt(from: RandomAccessFile, at: Long): Head {
    from.seek(at)
    val size = from.readInt().toLong() and 0xffffffffL
    val type = from.readInt()
    val whole = if (size == LARGE) from.readLong() else size
    return Head(type, whole, from.filePointer)
}

private const val HEADER = 8L

/** A size of 1 says that the box has a 64-bit one after its type. */
private const val LARGE = 1L

/** A size of 0 says that the box is the last and goes on to the end. */
private const val TO_THE_END = 0L

/** Where the kind of a track stands in the body of its hdlr box. */
private const val HANDLER = 8L

/** A finished recording has some twenty; a file made to be read forever may have as many as it has bytes. */
private const val MOST_BOXES = 10_000

private val MDAT = named("mdat")
private val MOOV = named("moov")
private val TRAK = named("trak")
private val MDIA = named("mdia")
private val HDLR = named("hdlr")
private val SOUND = named("soun")

/** Words, chapters and what describes a recording; not "vide", nor "pict" and "auxv", which show too. */
private val WITH_SOUND = setOf(SOUND) + listOf("text", "sbtl", "subt", "clcp", "meta", "hint").map(::named)

/** Four letters as the number they are read as. */
private fun named(type: String): Int = type.fold(0) { all, letter -> (all shl 8) or letter.code }
