package campuslife.android.ui

import android.text.format.Formatter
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.data.WrittenPage
import campuslife.android.sync.MaterialFiles.Reason
import java.io.File

/**
 * The handwriting of the document in the viewer (#17), by page from 0, and how far each layer of it came to this phone;
 * [shown] is false while the user reads the pages under it. A layer that changed shows as it was until what the Hub drew
 * of it anew is here, so handwriting never blinks away while the iPad writes.
 */
data class Ink(val pages: Map<Int, Page> = emptyMap(), val shown: Boolean = true) {
    data class Page(val layers: List<Layer>, val conflict: Boolean)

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

        /** It is fetched when its turn comes, a [large] one over a metered network too. */
        data class Coming(val large: Boolean = false) : Missing

        data class Unavailable(val reason: Reason) : Missing

        /** Over a metered network, [bytes] were still to come: nothing more comes until the user says yes. */
        data class Large(val bytes: Long) : Missing
    }

    data class Want(val overlay: String, val large: Boolean)

    /** Whether [written] has every layer there is here: a cache being filled again may not have them yet. */
    fun isIn(written: List<WrittenPage>): Boolean {
        val there = written.flatMapTo(HashSet()) { page -> page.layers.map { it.id } }
        return layers().all { it.id in there }
    }

    /** What is [written] now, with the overlays that are on this phone as [here] has them; what did not come before is fetched again. */
    fun rewritten(written: List<WrittenPage>, here: Map<String, File>): Ink {
        val before = layers().associateBy { it.id }
        return copy(
            pages = written.associate { page ->
                page.page to Page(
                    page.layers.map { layer ->
                        val was = before[layer.id]
                        val file = layer.overlay?.let(here::get)
                        val same = was != null && was.overlay == layer.overlay
                        when {
                            layer.overlay == null -> Layer(layer.id, null, was?.drawn, Missing.NotDrawn)
                            same && (was!!.missing == null || was.missing is Missing.Coming) -> was
                            file != null -> Layer(layer.id, layer.overlay, Copy(file), null)
                            same && was!!.missing is Missing.Large -> was
                            else -> Layer(layer.id, layer.overlay, was?.drawn, Missing.Coming())
                        }
                    },
                    page.conflict,
                )
            },
        )
    }

    /**
     * The overlay to fetch next for a viewer whose first page on screen is [at]: of the pages there first, then, when
     * [all] are to come, of those after them and then of those before.
     */
    fun wanted(at: Int, all: Boolean): Want? {
        val waiting = pages.filterValues { page -> page.layers.any { it.missing is Missing.Coming } }.keys
        val page = waiting.filter { it in at..at + ON_SCREEN }.minOrNull()
            ?: waiting.takeIf { all }?.let { some -> some.filter { it > at }.minOrNull() ?: some.maxOrNull() }
            ?: return null
        val layer = pages.getValue(page).layers.first { it.missing is Missing.Coming }
        return Want(layer.overlay!!, (layer.missing as Missing.Coming).large)
    }

    fun came(overlay: String, file: File): Ink = each { if (it.overlay == overlay) it.copy(drawn = Copy(file, it.losses), missing = null) else it }

    /** [overlay] did not come. What keeps any Blob from coming keeps all that wait from it, so they are not asked for one by one. */
    fun unavailable(overlay: String, reason: Reason): Ink = each {
        val waits = it.missing is Missing.Coming
        if (waits && (it.overlay == overlay || reason in Reason.entries)) it.copy(missing = Missing.Unavailable(reason)) else it
    }

    fun large(overlay: String, bytes: Long): Ink = each {
        if (it.overlay == overlay && it.missing is Missing.Coming) it.copy(missing = Missing.Large(bytes)) else it
    }

    /** The viewer found [file] gone: it is fetched again once, and then waits for the user. One of a layer that changed since only goes. */
    fun lost(file: File): Ink = each {
        when {
            it.drawn?.file != file -> it
            it.missing != null -> it.copy(drawn = null)
            it.losses > 0 -> it.copy(drawn = null, missing = Missing.Unavailable(Reason.CLEARED))
            else -> it.copy(drawn = null, missing = Missing.Coming(), losses = 1)
        }
    }

    /** The user asks for what page [page] lacks, a large one too; what else did not come is tried again with it. */
    fun asked(page: Int): Ink {
        val here = pages[page]?.layers.orEmpty().mapTo(HashSet()) { it.id }
        return each {
            when {
                it.missing is Missing.Unavailable -> it.copy(missing = Missing.Coming(), losses = 0)
                it.missing is Missing.Large && it.id in here -> it.copy(missing = Missing.Coming(large = true))
                else -> it
            }
        }
    }

    private fun layers(): List<Layer> = pages.values.flatMap { it.layers }

    private fun each(change: (Layer) -> Layer): Ink = copy(pages = pages.mapValues { (_, page) -> page.copy(layers = page.layers.map(change)) })

    companion object {
        /** The pages after the first on screen that may be there with it. */
        private const val ON_SCREEN = 3

        /** Why no Blob comes, whichever it is. */
        private val ANY_BLOB = setOf(Reason.NOT_PAIRED, Reason.OFFLINE, Reason.UNAUTHORIZED, Reason.OTHER_HUB, Reason.NO_ROOM)
    }
}

/** The handwriting a viewer shows, and what it tells of it: the switch turned, a file gone before it was drawn, a page's rest asked for. */
class InkView(
    val ink: Ink = Ink(),
    val onShow: (Boolean) -> Unit = {},
    val onLost: (File) -> Unit = {},
    val onFetch: (page: Int) -> Unit = {},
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

/** What is to be known of the handwriting [written] on page [index], from 0: a conflict, what of it is not on the page and why. */
@Composable
internal fun InkNotes(index: Int, written: Ink.Page, unread: Boolean, onFetch: (page: Int) -> Unit) {
    val missing = written.layers.mapNotNull { it.missing }.distinct()
    if (!written.conflict && !unread && missing.isEmpty()) return
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (written.conflict) Text(stringResource(R.string.pdf_ink_conflict), color = MaterialTheme.colorScheme.error)
        if (written.layers.any { it.missing != null && it.drawn != null }) Text(stringResource(R.string.pdf_ink_before))
        for (why in missing) {
            Text(
                when (why) {
                    Ink.Missing.NotDrawn -> stringResource(R.string.pdf_ink_not_drawn)
                    is Ink.Missing.Coming -> stringResource(R.string.pdf_ink_coming)
                    is Ink.Missing.Unavailable -> stringResource(R.string.pdf_ink_unavailable, stringResource(reasonText(why.reason)))
                    is Ink.Missing.Large -> stringResource(R.string.pdf_ink_large, Formatter.formatShortFileSize(context, why.bytes))
                },
            )
        }
        if (unread) Text(stringResource(R.string.pdf_ink_unreadable))
        if (missing.any { it is Ink.Missing.Unavailable || it is Ink.Missing.Large }) {
            OutlinedButton(onClick = { onFetch(index) }) { Text(stringResource(R.string.pdf_ink_fetch, index + 1)) }
        }
    }
}
