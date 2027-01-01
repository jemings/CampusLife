package campuslife.android.ui

import android.os.Bundle
import campuslife.android.data.CachedRow
import campuslife.android.search.Hit
import campuslife.android.search.Index
import campuslife.android.search.IndexReader
import campuslife.android.search.Looked
import campuslife.android.search.wordsOf
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The search over all that is on this phone (#311 decision 11). The [rows] are read and folded when it starts, followed while
 * it goes on, and let go as it is left: nothing of them is written anywhere. The shared texts, which [wordsIn] reads from their
 * originals, join what is found after the rows. The words typed and the thing open are all that
 * is kept for the process after this one ([saved]). The work runs in [scope], off the main thread in the app.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchModel(
    private val rows: () -> Flow<List<CachedRow>>,
    scope: CoroutineScope,
    private val details: Details = NoDetails,
    private val wordsIn: (sha256: String) -> String? = { null },
) {
    /** What there is to [query]: the things found, and how many were looked through. All of one [turn] were read since the last deletion for good. */
    data class Found(val query: String, val hits: List<Hit>, val looked: Looked, val pending: Boolean = false, val turn: Int = 0)

    /**
     * What shows the thing open as it lives on its own destination. This model alone opens and closes it, as something is
     * pressed, left or gone, and never because a screen is made again. It is called with the lock of this model held, so it
     * calls nothing here.
     */
    interface Details {
        /**
         * Opens the thing under [key] in the place of the one open; [hit] is what was found of it, null while it is not read.
         * False when the one open may not be left now, and stays.
         */
        fun open(key: String, hit: Hit?): Boolean

        /** One step back within the thing open; false when that would leave it. */
        fun back(): Boolean

        /** Ends what is open, sound and all. What was typed on it waits where it is opened again (D55). */
        fun close()

        /** [close] of what is thrown away or deleted: it is not open on its tab either. */
        fun gone()

        /** The app is not on the screen: nothing open, or about to be, sounds. */
        fun hush()

        fun saved(): Bundle?

        /** What a process before this one had open ([saved]). */
        fun restore(saved: Bundle)
    }

    private object NoDetails : Details {
        override fun open(key: String, hit: Hit?) = true

        override fun back() = false

        override fun close() = Unit

        override fun gone() = Unit

        override fun hush() = Unit

        override fun saved(): Bundle? = null

        override fun restore(saved: Bundle) = Unit
    }

    /** A turn of reading the rows; it begins anew with each. */
    private data class Reading(val on: Boolean = false, val turn: Int = 0)

    private val reading = MutableStateFlow(Reading())
    private val typed = MutableStateFlow("")
    private val shown = MutableStateFlow<Found?>(null)
    private val chosen = MutableStateFlow<Hit?>(null)
    private val on = MutableStateFlow(false)

    /** The key of the thing to open once the rows are read. */
    private var wanted: String? = null

    /** Guards what is published against the turn that ended meanwhile. */
    private val lock = Any()

    @Volatile
    private var index: Index? = null

    /** Whether the search is on the screen. */
    val searching: StateFlow<Boolean> = on.asStateFlow()

    val words: StateFlow<String> = typed.asStateFlow()

    /** Null while the rows are read. */
    val found: StateFlow<Found?> = shown.asStateFlow()

    /** The thing open over the results, or beside them. */
    val open: StateFlow<Hit?> = chosen.asStateFlow()

    init {
        scope.launch {
            reading.collectLatest { turn ->
                if (!turn.on) return@collectLatest
                val reader = IndexReader(wordsIn)
                val indexes = rows().conflate().transformLatest { rows ->
                    val context = currentCoroutineContext()
                    val first = reader.read(rows)
                    emit(first)
                    if (first.pending) emit(reader.readShared { context.ensureActive() })
                }
                combine(indexes, typed, ::Pair)
                    .mapLatest { (read, query) ->
                        val context = coroutineContext
                        read to Found(query, read.find(wordsOf(query)) { context.ensureActive() }, read.looked, read.pending, turn.turn)
                    }
                    .collect { (read, found) -> publish(turn, read, found) }
            }
        }
    }

    private fun publish(turn: Reading, read: Index, found: Found) = synchronized(lock) {
        if (reading.value != turn) return
        index = read
        shown.value = found
        // As the rows have it now: it may be renamed, and one in the trash or deleted is there no more. A shared text is not
        // there either until it is read.
        val key = openKey() ?: return
        chosen.value = read.hit(key) ?: chosen.value?.takeIf { read.pending }
        wanted = key.takeIf { chosen.value == null && read.pending }
        if (openKey() == null) details.gone()
    }

    /** Holding [lock]: the key of the thing open, read or not. */
    private fun openKey(): String? = chosen.value?.key ?: wanted

    fun start() = synchronized(lock) {
        on.value = true
        reading.update { it.copy(on = true) }
    }

    fun type(words: String) {
        typed.value = words
    }

    /** Opens the thing under [key], now or as the rows are read, and closes the one before; the one open, pressed again, stays as it is. */
    fun open(key: String) {
        synchronized(lock) {
            val here = index?.hit(key)
            if (key == openKey() || !details.open(key, here)) return
            chosen.value = here
            wanted = key.takeIf { here == null }
        }
    }

    /** The back key: a step back within the thing open, then out of it, and then out of the search. */
    fun back() {
        synchronized(lock) {
            if (chosen.value == null) leave() else if (!details.back()) close()
        }
    }

    /** Back to the results. */
    fun close() = end(details::close)

    /** Back to the results from what is thrown away. */
    fun closeGone() = end(details::gone)

    private fun end(ending: () -> Unit) = synchronized(lock) {
        chosen.value = null
        wanted = null
        ending()
    }

    fun hush() = synchronized(lock) { details.hush() }

    /** The search is left: its words, and all that was read, go with it. */
    fun leave() = synchronized(lock) {
        reading.update { Reading(turn = it.turn + 1) }
        on.value = false
        typed.value = ""
        drop()
        close()
    }

    /** Something was deleted for good: what is held of the rows goes at once, and they are read again. */
    fun forget() = synchronized(lock) {
        if (!on.value) return
        reading.update { it.copy(turn = it.turn + 1) }
        // What is open stays open until the rows are read anew, without the words it came with.
        chosen.value = chosen.value?.copy(title = "", others = emptyList())
        drop()
    }

    private fun drop() {
        index = null
        shown.value = null
    }

    /** Every text of the rows held now, for the test that nothing of what is deleted stays. */
    internal fun holding(): List<String> =
        index?.texts().orEmpty() + (shown.value?.hits.orEmpty() + listOfNotNull(chosen.value)).flatMap { listOf(it.title) + it.others }

    /** The words, unless they are more than the system keeps ([kept]), and what is open; null while there is no search. */
    fun saved(): Bundle? = synchronized(lock) {
        if (!on.value) return null
        Bundle().apply {
            listOf(Bundle().apply { putString(WORDS, typed.value) }).kept(FIELD_CHARS).forEach(::putAll)
            putString(OPEN, openKey())
            putBundle(DETAILS, details.saved())
        }
    }

    fun restore(saved: Bundle) {
        type(saved.getString(WORDS).orEmpty())
        saved.getBundle(DETAILS)?.let(details::restore)
        synchronized(lock) { wanted = saved.getString(OPEN) }
        start()
    }

    private companion object {
        const val WORDS = "words"
        const val OPEN = "open"
        const val DETAILS = "details"
    }
}
