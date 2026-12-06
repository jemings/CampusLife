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

    /** [text], [cut] when the text went on past [Excerpts.CHARS]. */
    data class Shown(val text: String, val cut: Boolean) : Excerpt

    /** The body did not come, for [reason]. */
    data class Unavailable(val reason: Reason) : Excerpt

    /** A large body over a metered network: an excerpt does not ask for it. */
    data object Large : Excerpt
}

/**
 * A web snapshot's text as an Inbox card cites it (#76 PR3 decisions 1 and 2). The text is the current extraction
 * Artifact of the snapshot Blob (subject blob:<snapshot>, [currentArtifact]); its body comes only through [open], which
 * is MaterialFiles.open and checks the sha256, and never with a yes to a large Blob. A doc_path shows the block whose
 * ref is that doc_path, else the head; a web_snapshot shows the head, its anchor not being a place the extracted text
 * keeps. At most [READ_BYTES] of the body are read and at most [CHARS] characters shown.
 */
class Excerpts(private val db: CampusLifeDatabase, private val open: (sha256: String, large: Boolean) -> Flow<Opened>) {
    /** The excerpt of the snapshot Blob [snapshot]: the block [at] names, or the head when [at] is null or names none. */
    data class Ask(val snapshot: String, val at: Locator.DocPath?)

    /** The excerpt [ask] shows, as its body comes. */
    fun of(ask: Ask): Flow<Excerpt> = flow {
        val body = bodyOf(ask.snapshot)
        if (body == null) {
            emit(Excerpt.None)
            return@flow
        }
        open(ask.snapshot, false).collect { opened ->
            emit(
                when (opened) {
                    is Opened.Progress -> Excerpt.Coming
                    is Opened.Unavailable -> Excerpt.Unavailable(opened.reason)
                    is Opened.Large -> Excerpt.Large
                    is Opened.Ready -> try {
                        opened.file.inputStream().use { read(it, ask.at) }
                    } catch (gone: FileNotFoundException) {
                        Excerpt.Unavailable(Reason.CLEARED)
                    }
                },
            )
        }
    }.flowOn(Dispatchers.IO)

    /** The content Blob of the snapshot's current extraction; null when there is none, or it is not an Artifact. */
    private fun bodyOf(snapshot: String): String? {
        val artifacts = db.cache().holding(EntityName.ARTIFACT.value, snapshot).mapNotNull(::parsed)
        val current = currentArtifact(artifacts, "blob:$snapshot", ArtifactType.EXTRACTION.value) ?: return null
        return try {
            Artifact.read(current).contentBlob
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
         * the head, the blocks' texts joined by a line feed. A body that is not one shows [Excerpt.None]; one cut short
         * shows the head read so far.
         */
        internal fun read(input: InputStream, at: Locator.DocPath?): Excerpt {
            val head = StringBuilder()
            var read = false
            try {
                JsonReader(InputStreamReader(Capped(input, READ_BYTES), Charsets.UTF_8)).use { json ->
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
                            if (block.cited) return shown(block.text.orEmpty())
                            if (block.text != null && head.length <= CHARS) {
                                if (head.isNotEmpty()) head.append('\n')
                                head.append(block.text, 0, minOf(block.text.length, CHARS + 1 - head.length))
                            }
                            if (at == null && head.length > CHARS) return shown(head.toString())
                        }
                        json.endArray()
                    }
                    json.endObject()
                }
            } catch (unread: IOException) {
                if (!read) return Excerpt.None
            } catch (unread: IllegalStateException) {
                if (!read) return Excerpt.None
            } catch (unread: NumberFormatException) {
                if (!read) return Excerpt.None
            }
            return if (head.isEmpty()) Excerpt.None else shown(head.toString())
        }

        private fun shown(text: String): Excerpt.Shown {
            if (text.length <= CHARS) return Excerpt.Shown(text, cut = false)
            val end = if (text[CHARS - 1].isHighSurrogate()) CHARS - 1 else CHARS
            return Excerpt.Shown(text.substring(0, end), cut = true)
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
