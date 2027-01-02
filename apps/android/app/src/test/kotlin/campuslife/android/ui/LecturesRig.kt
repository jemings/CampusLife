package campuslife.android.ui

import android.net.Uri
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CardMaker
import campuslife.android.data.FeedRead
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialFiles.Opened
import campuslife.android.data.MaterialFiles.Reason
import campuslife.android.data.MaterialShelf
import campuslife.android.data.UserData
import campuslife.android.play.Player
import campuslife.android.play.Sounds
import campuslife.android.play.Speaker
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow

/** "강의" over the store [db], with what opening each Blob leads to, and how much of the feed is here, as the test sets them. */
internal class LecturesRig(private val db: CampusLifeDatabase, private val folder: File) {
    val feed = MutableStateFlow(FeedRead.WHOLE)

    /** The time on the phone's clock. */
    @Volatile
    var now: Instant = Instant.parse("2026-03-04T01:00:00Z")

    /** What the recordings play with. */
    val sounds = Sounds()

    /** Whether the phone records. */
    val recording = MutableStateFlow(false)

    /** The Blobs asked for, in turn. */
    val asked = CopyOnWriteArrayList<String>()

    /** What was saved, by the text of what was read and where to. */
    val saved = CopyOnWriteArrayList<Pair<String, Uri>>()

    /** What a save waits for before it writes. */
    @Volatile
    var beforeSave: () -> Unit = {}
    private val opens = HashMap<String, () -> Flow<Opened>>()

    /** The Blob [sha256] is here, and is [text]. */
    fun here(sha256: String, text: String): File {
        val file = File(folder, sha256).apply { writeText(text) }
        on(sha256) { flow { emit(Opened.Ready(file)) } }
        return file
    }

    fun on(sha256: String, open: () -> Flow<Opened>) = synchronized(opens) { opens[sha256] = open }

    /** The app's one player. */
    fun onePlayer(scope: CoroutineScope): Player = Player(Speaker(sounds::open, sounds, recording), scope)

    fun model(scope: CoroutineScope, player: Player = onePlayer(scope)): LecturesModel {
        val shelf = MaterialShelf(db)
        return LecturesModel(
            Lectures(db, UserData(db), feed),
            ::open,
            shelf::named,
            player,
            { files -> opener(files, scope) },
            CardMaker(db),
            TestClock { now },
            scope,
        )
    }

    /** "자료" of the capture tab. */
    fun stock(scope: CoroutineScope, player: Player = onePlayer(scope)): StockModel {
        val lectures = Lectures(db, UserData(db), feed)
        return StockModel(lectures.observeStock(), lectures, ::open, MaterialShelf(db)::named, opener(MaterialShelf(db).observe(), scope), player, scope)
    }

    /** The evidence of a list, which [cites] and [turns] say may be open. */
    fun cited(
        scope: CoroutineScope,
        player: Player = onePlayer(scope),
        cites: () -> String? = { CitedEvidence.ALWAYS },
        turns: Flow<*> = emptyFlow<Unit>(),
        named: (sha256: String) -> MaterialShelf.Named = MaterialShelf(db)::named,
    ): CitedEvidence {
        val opener = opener(MaterialShelf(db).observe(), scope)
        return CitedEvidence(Lectures(db, UserData(db), feed), ::open, named, opener, player, scope, cites, turns)
    }

    private fun opener(files: Flow<List<MaterialShelf.Entry>>, scope: CoroutineScope): MaterialsModel {
        val shelf = MaterialShelf(db)
        return MaterialsModel(files, ::open, { from, to -> beforeSave(); saved += from.readText() to to }, {}, scope, shelf::named, shelf::observeNamed, feed = feed)
    }

    @Suppress("UNUSED_PARAMETER")
    private fun open(sha256: String, large: Boolean): Flow<Opened> {
        asked += sha256
        return synchronized(opens) { opens[sha256] }?.invoke() ?: flow { emit(Opened.Unavailable(Reason.NOT_HERE)) }
    }

    companion object {
        /** An Artifact body of the blocks [blocks], and the warnings [warnings], as JSON. */
        fun body(vararg blocks: String, warnings: String = "") = """{"blocks":[${blocks.joinToString(",")}],"v":1,"warnings":[$warnings]}"""

        fun block(id: String, text: String, type: String = "paragraph", refs: String = "", payload: String? = null) =
            """{"id":"$id","block_type":"$type","text":"$text","refs":[$refs]${payload?.let { ""","payload":$it""" }.orEmpty()}}"""

        fun slide(deck: String, at: Int) = """{"v":1,"kind":"slide","blob":"$deck","slide":$at}"""

        fun photo(blob: String) = """{"v":1,"kind":"image_region","blob":"$blob","box":[0,0,1,1]}"""

        /** A time of the file [of], or of the recording [of] as a whole ([capture]). */
        fun time(of: String, from: Long, to: Long, capture: Boolean = false) =
            """{"v":1,"kind":"media_time","${if (capture) "capture" else "blob"}":"$of","start_ms":$from,"end_ms":$to}"""

        fun page(blob: String, at: Int) = """{"v":1,"kind":"pdf_page","blob":"$blob","page":$at}"""
    }
}
