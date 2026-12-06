package campuslife.android.data

import android.util.JsonReader
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.wire.Locator
import campuslife.wire.Snapshot
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.BreakIterator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** What an Inbox card shows of a web snapshot's text. */
sealed interface Excerpt {
    /** Nothing to show: the snapshot is not extracted yet, or its body is not an extraction's text. */
    data object None : Excerpt

    /** The body is on its way. */
    data object Coming : Excerpt

    /**
     * [text], [cut] when the text went on past [Excerpts.CHARS]. [missed] when no block of the body is the doc_path
     * asked for, and [text] is the head in its place.
     */
    data class Shown(val text: String, val cut: Boolean, val missed: Boolean = false) : Excerpt

    /** The body did not come, for [reason]. */
    data class Unavailable(val reason: Reason) : Excerpt

    /** A large body over a metered network, [bytes] still to come: it comes only on the user's yes. */
    data class Large(val bytes: Long) : Excerpt
}

/** Where an Inbox card's excerpts come from. */
interface ExcerptSource {
    /** What [ask] showed when it was last read, so a card drawn again shows it at once; null when it was not read. */
    fun kept(ask: Excerpts.Ask): Excerpt?

    /** The excerpt [ask] shows, as its body comes; [large] is the user's yes to a large body over a metered network. */
    fun of(ask: Excerpts.Ask, large: Boolean = false): Flow<Excerpt>
}

/**
 * A web snapshot's text as an Inbox card cites it (#76 PR3 decisions 1 and 2). The text is the body of the current
 * extraction Artifact of the snapshot Blob, as Review puts it on the card ([Extraction]); the body comes only through
 * [open], which is MaterialFiles.open and checks the sha256, and a large Blob only with the user's yes. A doc_path shows
 * the block whose ref is that doc_path, else the head, said to be one; a web_snapshot shows the head, its anchor not
 * being a place the extracted text keeps. At most [READ_BYTES] of the body are read and at most [CHARS] characters
 * shown. What an ask showed is kept, so it is read once, not each time its card is drawn, until the copies are cleared:
 * [clears] counts the clears, the user's and a move to another Hub alike (HubCopies.clears).
 */
class Excerpts(private val open: (sha256: String, large: Boolean) -> Flow<Opened>, private val clears: () -> Long) : ExcerptSource {
    /** The extraction Artifact [id] whose content Blob [body] is a snapshot's text. */
    data class Extraction(val id: String, val body: String)

    /**
     * The excerpt of the snapshot Blob [snapshot] from its extraction [extraction]: the block [at] names, or the head
     * when [at] is null or names none. It is the key of what is kept, so a newer extraction is asked anew.
     */
    data class Ask(val snapshot: String, val extraction: Extraction, val at: Locator.DocPath?)

    /** What an ask showed, read before the [clears]th clear. */
    private class Read(val excerpt: Excerpt, val clears: Long)

    /** The asks read lately, the least lately used dropped first; guarded by itself. */
    private val known = object : LinkedHashMap<Ask, Read>(KEPT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Ask, Read>?): Boolean = size > KEPT
    }

    override fun kept(ask: Ask): Excerpt? = synchronized(known) {
        val read = known[ask] ?: return null
        if (read.clears == clears()) {
            read.excerpt
        } else {
            known.remove(ask)
            null
        }
    }

    /**
     * Reads the body once: an ask kept shows what it showed. A copy gone before it was read is fetched again once, as
     * MaterialFiles' Ready says, then told as cleared. Only what the body says is kept, not why it did not come.
     */
    override fun of(ask: Ask, large: Boolean): Flow<Excerpt> = flow {
        kept(ask)?.let {
            emit(it)
            return@flow
        }
        val clearsBefore = clears()
        var fetchedAgain = false
        while (true) {
            var gone = false
            open(ask.extraction.body, large).collect { opened ->
                when (opened) {
                    is Opened.Progress -> emit(Excerpt.Coming)
                    is Opened.Unavailable -> emit(Excerpt.Unavailable(opened.reason))
                    is Opened.Large -> emit(Excerpt.Large(opened.bytes))
                    is Opened.Ready -> {
                        val excerpt = try {
                            opened.file.inputStream().use { read(it, ask.at) }
                        } catch (lost: FileNotFoundException) {
                            null
                        }
                        when {
                            excerpt != null -> {
                                synchronized(known) { known[ask] = Read(excerpt, clearsBefore) }
                                emit(excerpt)
                            }
                            fetchedAgain -> emit(Excerpt.Unavailable(Reason.CLEARED))
                            else -> gone = true
                        }
                    }
                }
            }
            if (!gone) return@flow
            fetchedAgain = true
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        /** The characters an excerpt shows at most. */
        const val CHARS = 500

        /** The bytes of an extraction body read at most: a block past them is not found, and the head shows. */
        const val READ_BYTES = 1L shl 20

        /** The characters of the head read at most: past [CHARS], so a cut can find where a grapheme ends. */
        private const val LOOK = 2 * CHARS

        /** The asks whose excerpts are kept. */
        private const val KEPT = 256

        /** The Blob a Locator that may rest on a web page names: a web_snapshot's, or a doc_path's (citations.py). */
        fun pageOf(locator: Locator): String? = when (locator) {
            is Locator.WebSnapshot -> locator.blob
            is Locator.DocPath -> locator.blob
            else -> null
        }

        /**
         * The excerpt [locator] has (#76 PR3 decision 2): a web_snapshot's head, or a doc_path's block when its Blob is a
         * web snapshot among [snapshots]; no other kind or document has one, nor a snapshot without an extraction among
         * [extractions], by the Blob it is of.
         */
        fun ask(locator: Locator, snapshots: Map<String, Snapshot>, extractions: Map<String, Extraction>): Ask? {
            val blob = pageOf(locator) ?: return null
            if (locator is Locator.DocPath && blob !in snapshots) return null
            val extraction = extractions[blob] ?: return null
            return Ask(blob, extraction, locator as? Locator.DocPath)
        }

        /**
         * Reads an extraction body (artifact/extraction) block by block: the text of the block whose refs hold [at], or
         * the head, the blocks' texts joined by a line feed. A body that is not one, or whose bytes are not UTF-8,
         * shows [Excerpt.None]; one cut short, at [READ_BYTES] or otherwise, shows the head read so far.
         */
        internal fun read(input: InputStream, at: Locator.DocPath?): Excerpt {
            val head = StringBuilder()
            var read = false
            val capped = Capped(input, READ_BYTES)
            val utf8 = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            try {
                JsonReader(InputStreamReader(capped, utf8)).use { json ->
                    json.beginObject()
                    while (json.hasNext()) {
                        if (json.nextName() != "blocks") {
                            json.skipValue()
                            continue
                        }
                        json.beginArray()
                        read = true
                        while (json.hasNext()) {
                            val block = block(json, at)
                            if (block.cited) return shown(block.text.orEmpty(), missed = false)
                            if (block.text != null && head.length < LOOK) {
                                if (head.isNotEmpty()) head.append('\n')
                                head.append(block.text, 0, minOf(block.text.length, LOOK - head.length))
                            }
                            if (at == null && head.length >= LOOK) return shown(head.toString(), missed = false)
                        }
                        json.endArray()
                    }
                    json.endObject()
                }
            } catch (undecodable: CharacterCodingException) {
                // A character the cap cut in two is the end of what was read; any other is not text.
                if (!capped.spent || !read) return Excerpt.None
            } catch (unread: IOException) {
                if (!read) return Excerpt.None
            } catch (unread: IllegalStateException) {
                if (!read) return Excerpt.None
            } catch (unread: NumberFormatException) {
                if (!read) return Excerpt.None
            }
            return if (head.isEmpty()) Excerpt.None else shown(head.toString(), missed = at != null)
        }

        /** [text] up to [CHARS], cut where a grapheme ends (java.text.BreakIterator, API 1). */
        private fun shown(text: String, missed: Boolean): Excerpt.Shown {
            if (text.length <= CHARS) return Excerpt.Shown(text, cut = false, missed = missed)
            val graphemes = BreakIterator.getCharacterInstance().apply { setText(text) }
            val end = if (graphemes.isBoundary(CHARS)) CHARS else graphemes.preceding(CHARS)
            return Excerpt.Shown(text.substring(0, end), cut = true, missed = missed)
        }

        private class Block(val text: String?, val cited: Boolean)

        private fun block(json: JsonReader, at: Locator.DocPath?): Block {
            var text: String? = null
            var cited = false
            json.beginObject()
            while (json.hasNext()) {
                when (json.nextName()) {
                    "text" -> text = json.nextString()
                    "refs" -> {
                        json.beginArray()
                        while (json.hasNext()) if (ref(json, at)) cited = true
                        json.endArray()
                    }
                    else -> json.skipValue()
                }
            }
            json.endObject()
            return Block(text, cited)
        }

        /** Whether the ref read from [json] is the doc_path [at]. */
        private fun ref(json: JsonReader, at: Locator.DocPath?): Boolean {
            var kind: String? = null
            var blob: String? = null
            var headings: List<String>? = null
            var index: Long? = null
            json.beginObject()
            while (json.hasNext()) {
                when (json.nextName()) {
                    "kind" -> kind = json.nextString()
                    "blob" -> blob = json.nextString()
                    "block_index" -> index = json.nextLong()
                    "heading_path" -> headings = buildList {
                        json.beginArray()
                        while (json.hasNext()) add(json.nextString())
                        json.endArray()
                    }
                    else -> json.skipValue()
                }
            }
            json.endObject()
            return at != null && kind == "doc_path" && blob == at.blob && headings == at.headingPath && index == at.blockIndex
        }
    }

    /** At most [left] bytes of [input]; then the end. */
    private class Capped(input: InputStream, private var left: Long) : FilterInputStream(input) {
        /** Whether the cap was reached, so what follows was not read. */
        val spent: Boolean get() = left <= 0

        override fun read(): Int {
            if (left <= 0) return -1
            return super.read().also { if (it >= 0) left-- }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            return super.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }
    }
}
