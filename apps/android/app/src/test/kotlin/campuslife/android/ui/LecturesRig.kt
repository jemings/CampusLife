package campuslife.android.ui

import android.net.Uri
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.FeedRead
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialShelf
import campuslife.android.data.UserData
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow

/** "강의" over the store [db], with what opening each Blob leads to, and how much of the feed is here, as the test sets them. */
internal class LecturesRig(private val db: CampusLifeDatabase, private val folder: File) {
    val feed = MutableStateFlow(FeedRead.WHOLE)

    /** The moves to another Hub. */
    val moves = MutableStateFlow(0)

    /** The Blobs asked for, in turn. */
    val asked = CopyOnWriteArrayList<String>()

    /** What was saved, by the text of what was read and where to. */
    val saved = CopyOnWriteArrayList<Pair<String, Uri>>()
    private val opens = HashMap<String, () -> Flow<Opened>>()

    /** The Blob [sha256] is here, and is [text]. */
    fun here(sha256: String, text: String): File {
        val file = File(folder, sha256).apply { writeText(text) }
        on(sha256) { flow { emit(Opened.Ready(file)) } }
        return file
    }

    fun on(sha256: String, open: () -> Flow<Opened>) = synchronized(opens) { opens[sha256] = open }

    fun model(scope: CoroutineScope): LecturesModel {
        val shelf = MaterialShelf(db)
        return LecturesModel(
            Lectures(db, UserData(db), feed),
            ::open,
            shelf::named,
            { files -> MaterialsModel(files, ::open, { from, to -> saved += from.readText() to to }, {}, scope, shelf::named, shelf::observeNamed, moves, feed) },
            moves,
            scope,
        )
    }

    @Suppress("UNUSED_PARAMETER")
    private fun open(sha256: String, large: Boolean): Flow<Opened> {
        asked += sha256
        return synchronized(opens) { opens[sha256] }?.invoke() ?: flow { emit(Opened.Unavailable(Reason.OFFLINE)) }
    }

    companion object {
        /** An Artifact body of the blocks [blocks], and the warnings [warnings], as JSON. */
        fun body(vararg blocks: String, warnings: String = "") = """{"blocks":[${blocks.joinToString(",")}],"v":1,"warnings":[$warnings]}"""

        fun block(id: String, text: String, type: String = "paragraph", refs: String = "", payload: String? = null) =
            """{"id":"$id","block_type":"$type","text":"$text","refs":[$refs]${payload?.let { ""","payload":$it""" }.orEmpty()}}"""

        fun slide(deck: String, at: Int) = """{"v":1,"kind":"slide","blob":"$deck","slide":$at}"""

        fun page(blob: String, at: Int) = """{"v":1,"kind":"pdf_page","blob":"$blob","page":$at}"""
    }
}
