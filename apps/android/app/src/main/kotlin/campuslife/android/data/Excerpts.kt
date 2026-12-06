package campuslife.android.data

import android.util.JsonReader
import android.util.Log
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.wire.Artifact
import campuslife.wire.ArtifactType
import campuslife.wire.EntityName
import campuslife.wire.Locator
import campuslife.wire.Snapshot
import campuslife.wire.currentArtifact
import campuslife.wire.wireJson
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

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
 * A web snapshot's text as an Inbox card cites it (#76 PR3 decisions 1 and 2). The text is the current extraction
 * Artifact of the snapshot Blob (subject blob:<snapshot>, [currentArtifact]); its body comes only through [open], which
 * is MaterialFiles.open and checks the sha256, and a large Blob only with the user's yes. A doc_path shows the block
 * whose ref is that doc_path, else the head, said to be one; a web_snapshot shows the head, its anchor not being a place
 * the extracted text keeps. At most [READ_BYTES] of the body are read and at most [CHARS] characters shown. What an
 * ask showed is kept for its extraction, so it is read once, not each time its card is drawn.
 */
class Excerpts(private val db: CampusLifeDatabase, private val open: (sha256: String, large: Boolean) -> Flow<Opened>) : ExcerptSource {
    /** The excerpt of the snapshot Blob [snapshot]: the block [at] names, or the head when [at] is null or names none. */
    data class Ask(val snapshot: String, val at: Locator.DocPath?)

    /** What an ask showed, read from the extraction Artifact [extraction]. */
    private class Read(val extraction: String, val excerpt: Excerpt)

    /** The asks read lately, the least lately used dropped first; guarded by itself. */
    private val known = object : LinkedHashMap<Ask, Read>(KEPT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Ask, Read>?): Boolean = size > KEPT
    }

    override fun kept(ask: Ask): Excerpt? = synchronized(known) { known[ask]?.excerpt }

    /**
     * Reads the body once for each extraction: an ask read from the current one shows what it showed. A copy gone
     * before it was read is fetched again once, as MaterialFiles' Ready says, then told as cleared.
     */
    override fun of(ask: Ask, large: Boolean): Flow<Excerpt> = flow {
        val extraction = extractionOf(ask.snapshot)
        if (extraction == null) {
            emit(Excerpt.None)
            return@flow
        }
        synchronized(known) { known[ask] }?.takeIf { it.extraction == extraction.id }?.let {
            emit(it.excerpt)
            return@flow
        }
        var fetchedAgain = false
        while (true) {
            var gone = false
            open(extraction.contentBlob, large).collect { opened ->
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
                                synchronized(known) { known[ask] = Read(extraction.id, excerpt) }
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

    /** The snapshot's current extraction; null when there is none, or it is not an Artifact. */
    private fun extractionOf(snapshot: String): Artifact? {
        val artifacts = db.cache().holding(EntityName.ARTIFACT.value, snapshot).mapNotNull(::parsed)
        val current = currentArtifact(artifacts, "blob:$snapshot", ArtifactType.EXTRACTION.value) ?: return null
        return try {
            Artifact.read(current)
        } catch (unreadable: IllegalArgumentException) {
            Log.w(TAG, "the extraction of $snapshot cannot be read", unreadable)
            null
        }
    }

    private fun parsed(row: CachedRow): JsonObject? = try {
        wireJson.parseToJsonElement(row.data).jsonObject
    } catch (unreadable: IllegalArgumentException) {
        null
    }

    companion object {
        private const val TAG = "Excerpts"

        /** The characters an excerpt shows at most. */
        const val CHARS = 500

        /** The bytes of an extraction body read at most: a block past them is not found, and the head shows. */
        const val READ_BYTES = 1L shl 20

        /** The characters of the head read at most: past [CHARS], so a cut can find where a grapheme ends. */
        private const val LOOK = 2 * CHARS

        /** The asks whose excerpts are kept. */
        private const val KEPT = 256

        /**
         * The excerpt [locator] has (#76 PR3 decision 2): a web_snapshot's head, or a doc_path's block when its Blob is a
         * web snapshot among [snapshots]; no other kind or document has one.
         */
        fun ask(locator: Locator, snapshots: Map<String, Snapshot>): Ask? = when (locator) {
            is Locator.WebSnapshot -> Ask(locator.blob, null)
            is Locator.DocPath -> if (locator.blob in snapshots) Ask(locator.blob, locator) else null
            else -> null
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
                JsonReader(InputStreamReader(capped, Charsets.UTF_8)).use { json ->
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
