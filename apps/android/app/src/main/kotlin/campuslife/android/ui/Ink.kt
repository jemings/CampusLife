package campuslife.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.data.FeedRead
import campuslife.android.data.WrittenLayer
import campuslife.android.data.WrittenPage
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.sync.Route
import java.io.File

/**
 * The handwriting of the document in the viewer (#17), by page from 0, and how far each layer of it came to this phone;
 * [shown] is false while the user reads the pages under it. A layer that changed shows as it was until what the Hub drew
 * of it anew is here, so handwriting never blinks away while the iPad writes. [read] is how much of the Hub's feed the
 * pages are from: before it is whole there may be more handwriting than is told here. The pages off the screen are fetched
 * too, ahead of their need, unless the way to the Hub keeps them from it ([unreached]) or that [ended] for this open of the
 * document; [clears] is how many times the copies were cleared before it.
 */
data class Ink(
    val pages: Map<Int, Page> = emptyMap(),
    val shown: Boolean = true,
    val read: FeedRead = FeedRead.WHOLE,
    val unreached: Stop? = null,
    val ended: Stop? = null,
    val clears: Long = 0,
) {
    /** [asked] once the user asked for what the page lacks, until that came: it is fetched as one on the screen is. */
    data class Page(val layers: List<Layer>, val conflict: Boolean, val asked: Boolean = false) {
        /**
         * What the page says of its handwriting, always one thing: null when all of it is drawn as it is now. [unread]
         * are the files the viewer could not draw.
         */
        fun said(unread: Set<File> = emptySet()): Said? {
            val out = layers.filter { it.drawn == null || it.drawn.file in unread }
            val old = layers.filter { it.missing != null }
            return when {
                out.isNotEmpty() -> Said(if (out.size == layers.size) Extent.NONE else Extent.PART, whyOf(out))
                old.isNotEmpty() -> Said(Extent.BEFORE, whyOf(old))
                else -> null
            }
        }

        private fun whyOf(layers: List<Layer>): Missing = layers.map { it.missing ?: Missing.Unreadable }.minBy { rank(it) }

        /** Whether the user can have something of the page fetched. */
        fun fetchable(): Boolean = layers.any { it.missing is Missing.Unavailable || it.missing is Missing.NotAhead }
    }

    /** Why nothing is fetched ahead. */
    enum class Stop { METERED, NO_NETWORK, NO_ROOM, CLEARED }

    /** How much of a page's handwriting shows: none, all but a part, or all of it with some as it was before it changed. */
    enum class Extent { NONE, PART, BEFORE }

    data class Said(val extent: Extent, val why: Missing)

    /**
     * One layer: [overlay] is the Blob that shows it as it is now, [drawn] the one drawn, and [missing] why [overlay] is not
     * that one; null when it is. [losses] is how many times the copy was gone when the viewer came to draw it.
     */
    data class Layer(val id: String, val overlay: String?, val drawn: Copy?, val missing: Missing?, val losses: Int = 0)

    /** The [file] of an overlay; one fetched again after a loss differs by [time], so the page draws again. */
    data class Copy(val file: File, val time: Int = 0)

    sealed interface Missing {
        /** The Hub has not drawn it yet, or could not. */
        data object NotDrawn : Missing

        /** It is fetched when its turn comes; without an overlay, the feed read again has not told of one yet. */
        data object Coming : Missing

        data class Unavailable(val reason: Reason) : Missing

        /** Its page is off the screen, and nothing is fetched ahead for [stop]: never a layer's [Layer.missing], only what [told] says. */
        data class NotAhead(val stop: Stop) : Missing

        /** Its overlay is more than this phone draws ([MOST_OVERLAY_BYTES][campuslife.android.sync.MaterialFiles.MOST_OVERLAY_BYTES]). */
        data object TooMuch : Missing

        /** The file is here and did not draw: never a layer's [Layer.missing], only what [Page.said] tells. */
        data object Unreadable : Missing
    }

    /** An overlay to fetch; [aheadSince] is the [clears] of one no page on the screen waits for, null of another. */
    data class Want(val overlay: String, val aheadSince: Long?)

    /** Whether [written] has every layer there is here: a cache being filled again may not have them yet. */
    private fun isIn(written: List<WrittenPage>): Boolean {
        val there = written.flatMapTo(HashSet()) { page -> page.layers.map { it.id } }
        return layers().all { it.id in there }
    }

    /**
     * What is [written] now, with the overlays that are on this phone as [here] has them; what did not come before is
     * fetched again. While the feed is [read] again, what is missing may still come: a layer or an overlay not there is no
     * change of the handwriting.
     */
    fun rewritten(written: List<WrittenPage>, here: Map<String, File>, read: FeedRead): Ink {
        val again = read == FeedRead.AGAIN
        if (again && !isIn(written)) return copy(read = read)
        val before = layers().associateBy { it.id }
        return copy(
            pages = written.associate { page ->
                page.page to Page(
                    page.layers.map { rewritten(it, before[it.id], here, again) },
                    page.conflict,
                    asked = pages[page.page]?.let { it.asked && it.layers.any(::waits) } == true,
                )
            },
            read = read,
        )
    }

    private fun rewritten(layer: WrittenLayer, was: Layer?, here: Map<String, File>, again: Boolean): Layer {
        val overlay = layer.overlay
        if (overlay == null) {
            if (again) return was ?: Layer(layer.id, null, null, Missing.Coming)
            return Layer(layer.id, null, was?.drawn, Missing.NotDrawn)
        }
        val file = here[overlay]
        return when {
            was != null && was.overlay == overlay && was.missing !is Missing.Unavailable -> was
            file != null -> Layer(layer.id, overlay, Copy(file), null)
            else -> Layer(layer.id, overlay, was?.drawn, Missing.Coming)
        }
    }

    /**
     * The overlay to fetch next for a viewer whose first page on screen is [at]: of the pages there first, then of those
     * after them and then of those before.
     */
    fun wanted(at: Int): Want? {
        val waiting = pages.filterValues { page -> page.layers.any(::waits) }.keys
        val page = waiting.filter { onScreen(it, at) }.minOrNull()
            ?: waiting.takeIf { stop == null }?.let { some -> some.filter { it > at }.minOrNull() ?: some.maxOrNull() }
            ?: return null
        return Want(pages.getValue(page).layers.first(::waits).overlay!!, clears.takeUnless { onScreen(page, at) })
    }

    private val stop: Stop? get() = ended ?: unreached

    /** Page [index] as a viewer whose first page on screen is [at] tells of it: what is not on its way does not say that it comes. */
    fun told(index: Int, at: Int): Page? {
        val page = pages[index] ?: return null
        val why = stop?.takeUnless { onScreen(index, at) } ?: return page
        return page.copy(layers = page.layers.map { if (waits(it)) it.copy(missing = Missing.NotAhead(why)) else it })
    }

    /** The overlays drawn on the pages on screen. */
    fun seen(at: Int): List<String> =
        pages.filterKeys { onScreen(it, at) }.values.flatMap { it.layers }.filter { it.missing == null }.mapNotNull { it.overlay }

    private fun waits(layer: Layer): Boolean = layer.missing == Missing.Coming && layer.overlay != null

    private fun onScreen(page: Int, at: Int): Boolean = page in at..at + ON_SCREEN || pages.getValue(page).asked

    fun came(overlay: String, file: File): Ink = each { if (it.overlay == overlay) it.copy(drawn = Copy(file, it.losses), missing = null) else it }

    fun tooMuch(overlay: String): Ink = each { if (it.overlay == overlay && waits(it)) it.copy(missing = Missing.TooMuch) else it }

    /**
     * What [want] names did not come to a viewer at page [at]. One fetched ahead that had no place, or was cleared, only
     * ends the fetching ahead: its page asks for it when it is turned to. What keeps any Blob from coming keeps all that
     * wait from it, and a clear those on the screen, so they are not asked for one by one.
     */
    fun unavailable(want: Want, reason: Reason, at: Int): Ink {
        if (want.aheadSince != null) {
            if (reason == Reason.NO_ROOM) return copy(ended = Stop.NO_ROOM)
            if (reason == Reason.CLEARED) return copy(ended = Stop.CLEARED)
        }
        return copy(
            pages = pages.mapValues { (index, page) ->
                val all = reason in ANY_BLOB || (reason == Reason.CLEARED && onScreen(index, at))
                page.copy(
                    layers = page.layers.map {
                        if (waits(it) && (all || it.overlay == want.overlay)) it.copy(missing = Missing.Unavailable(reason)) else it
                    },
                )
            },
        )
    }

    /** The viewer found [file] gone: it is fetched again once, and then waits for the user. One of a layer that changed since only goes. */
    fun lost(file: File): Ink = each {
        when {
            it.drawn?.file != file -> it
            it.missing != null -> it.copy(drawn = null)
            it.losses > 0 -> it.copy(drawn = null, missing = Missing.Unavailable(Reason.CLEARED))
            else -> it.copy(drawn = null, missing = Missing.Coming, losses = 1)
        }
    }

    /** The user asks for what page [page] lacks; what else did not come is tried again with it. */
    fun asked(page: Int): Ink {
        val again = each { if (it.missing is Missing.Unavailable) it.copy(missing = Missing.Coming, losses = 0) else it }
        return again.copy(pages = again.pages.mapValues { (index, of) -> if (index == page) of.copy(asked = true) else of })
    }

    /** The way to the Hub is [route] now: what found none over the one before is tried again. */
    fun rerouted(route: Route): Ink =
        each { if (it.missing == Missing.Unavailable(Reason.OFFLINE)) it.copy(missing = Missing.Coming) else it }.copy(
            unreached = when {
                route.network == null && !campuslife.android.data.Mutants.on("no-network-is-metered") -> Stop.NO_NETWORK
                route.metered || route.network == null -> Stop.METERED
                else -> null
            },
        )

    /** As the same document is opened again without being closed: what the user chose for it stays. */
    fun reopened(): Ink = copy(pages = emptyMap())

    private fun layers(): List<Layer> = pages.values.flatMap { it.layers }

    private fun each(change: (Layer) -> Layer): Ink = copy(pages = pages.mapValues { (_, page) -> page.copy(layers = page.layers.map(change)) })

    companion object {
        /** The pages after the first on screen that may be there with it. */
        private const val ON_SCREEN = 3

        /** Why no Blob comes, whichever it is. */
        private val ANY_BLOB = setOf(Reason.NOT_PAIRED, Reason.OFFLINE, Reason.UNAUTHORIZED, Reason.OTHER_HUB, Reason.NO_ROOM)

        /** Of several reasons on one page the least is told: what the user can act on first, what passes by itself last. */
        private fun rank(why: Missing): Int = when (why) {
            is Missing.Unavailable -> 0
            is Missing.NotAhead -> 1
            Missing.TooMuch -> 2
            Missing.Unreadable -> 3
            Missing.NotDrawn -> 4
            Missing.Coming -> 5
        }
    }
}

/**
 * The handwriting a viewer shows, [at] the first page it told to be on screen, and what it tells of it: the switch turned,
 * a file gone before it was drawn, a page's rest asked for.
 */
class InkView(
    val ink: Ink = Ink(),
    val onShow: (Boolean) -> Unit = {},
    val onLost: (File) -> Unit = {},
    val onFetch: (page: Int) -> Unit = {},
    val at: Int = 0,
)

/** How many pages have handwriting, and whether it shows. */
@Composable
internal fun InkSwitch(view: InkView) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(view.ink.shown, role = Role.Switch, onValueChange = view.onShow)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.pdf_ink_show, view.ink.pages.size), Modifier.weight(1f))
        Switch(view.ink.shown, onCheckedChange = null)
    }
}

/** What is to be known of the handwriting [written] on page [index], from 0: a conflict, and the one thing [Ink.Page.said] tells. */
@Composable
internal fun InkNotes(index: Int, written: Ink.Page, unread: Set<File>, onFetch: (page: Int) -> Unit) {
    val said = written.said(unread)
    if (!written.conflict && said == null) return
    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (written.conflict) Text(stringResource(R.string.pdf_ink_conflict), color = MaterialTheme.colorScheme.error)
        if (said != null) Text(textOf(said))
        if (written.fetchable()) OutlinedButton(onClick = { onFetch(index) }) { Text(stringResource(R.string.pdf_ink_fetch, index + 1)) }
    }
}

@Composable
private fun textOf(said: Ink.Said): String {
    val (none, part, before) = when (said.why) {
        Ink.Missing.NotDrawn -> Triple(R.string.pdf_ink_not_drawn, R.string.pdf_ink_part_not_drawn, R.string.pdf_ink_before)
        Ink.Missing.Coming -> Triple(R.string.pdf_ink_coming, R.string.pdf_ink_part_coming, R.string.pdf_ink_before)
        is Ink.Missing.Unavailable, is Ink.Missing.NotAhead ->
            Triple(R.string.pdf_ink_unavailable, R.string.pdf_ink_part_unavailable, R.string.pdf_ink_before_unavailable)
        Ink.Missing.TooMuch -> Triple(R.string.pdf_ink_too_much, R.string.pdf_ink_part_too_much, R.string.pdf_ink_before_too_much)
        Ink.Missing.Unreadable -> Triple(R.string.pdf_ink_unreadable, R.string.pdf_ink_part_unreadable, R.string.pdf_ink_part_unreadable)
    }
    val text = when (said.extent) {
        Ink.Extent.NONE -> none
        Ink.Extent.PART -> part
        Ink.Extent.BEFORE -> before
    }
    val reason = when (val why = said.why) {
        // The words of the material's own page tell to open it again, which is not what helps here.
        is Ink.Missing.Unavailable -> if (why.reason == Reason.CLEARED) R.string.pdf_ink_cleared else reasonText(why.reason)
        is Ink.Missing.NotAhead -> when (why.stop) {
            Ink.Stop.METERED -> R.string.pdf_ink_metered
            Ink.Stop.NO_NETWORK -> R.string.pdf_ink_no_network
            Ink.Stop.NO_ROOM -> R.string.pdf_ink_no_place
            Ink.Stop.CLEARED -> R.string.pdf_ink_cleared
        }
        else -> return stringResource(text)
    }
    return stringResource(text, stringResource(reason))
}

/** What the document says of its handwriting while the feed it is from is not known to be whole; null when there is nothing to say. */
internal fun unknownText(ink: Ink): Int? = when (ink.read) {
    FeedRead.AGAIN -> R.string.pdf_ink_again
    FeedRead.UNKNOWN -> if (ink.pages.isNotEmpty() && campuslife.android.data.Mutants.on("unknown-says-nothing")) null else if (ink.pages.isEmpty()) R.string.pdf_ink_none_here else R.string.pdf_ink_some_here
    FeedRead.WHOLE -> null
}
