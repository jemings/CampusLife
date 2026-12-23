package campuslife.android.ui

import android.net.Uri
import android.util.Log
import campuslife.android.data.FeedRead
import campuslife.android.data.MaterialShelf
import campuslife.android.data.WrittenPage
import campuslife.android.data.over
import campuslife.android.data.purged
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Overlay
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.sync.Route
import campuslife.wire.Jump
import campuslife.wire.Material
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** What pressing on "Hub의 자료" asks for. */
interface MaterialActions {
    /** Opens what [entry] opens, in the viewer; nothing while another original is being saved, nor does [export]. */
    fun view(entry: MaterialShelf.Entry)

    /** Fetches what [subject] saves, then asks where to save it: a shelf file's original, a cited Blob itself. */
    fun export(subject: MaterialsModel.Subject)

    /** Fetches [entry]'s original, then asks where to save it. */
    fun export(entry: MaterialShelf.Entry) = export(MaterialsModel.Subject.Shelved(entry))

    /**
     * The answer to "save as" for the export of the subject whose [MaterialsModel.Subject.key] is [subject]: the
     * document the system made, [to], or null when the user cancelled. It may come to a model the process made again,
     * with no open behind it.
     */
    fun chosen(subject: String, to: Uri?)

    /** The user's yes to a large Blob over a metered network. */
    fun fetchLarge()

    /** Does again what the session did, from the start. */
    fun retry()

    fun close()

    /** The viewer found the file it was given gone. */
    fun lost()

    /** The viewer of the open shown as [attempt] ([MaterialsModel.Step.Showing]) shows page [page], from 0. */
    fun turned(attempt: Int, page: Int)

    /** Shows the handwriting of the document, or the pages without it, while it is open. */
    fun showInk(shown: Boolean)

    /** Fetches the handwriting page [page] lacks, from 0. */
    fun fetchInk(page: Int)

    /** The viewer found [overlay], the file of handwriting it was given, gone. */
    fun inkLost(overlay: File)
}

/**
 * Where the handwriting of an open document comes from (#17): [pages] is Handwriting.observe, [held], [seen], [fetch] and
 * [clears] are MaterialFiles' overlayHeld, overlaySeen, overlay and clears, and [routes] tells at once and at each change
 * how the Hub is reached: over a metered network only the pages on screen are fetched.
 */
class InkSource(
    val pages: (pdf: String) -> Flow<List<WrittenPage>>,
    val held: (sha256: String) -> File?,
    val seen: (sha256: String) -> Unit,
    val fetch: suspend (sha256: String, pdf: String, aheadSince: Long?) -> Overlay,
    val clears: () -> Long,
    val routes: Flow<Route>,
)

/**
 * "Hub의 자료" in the capture tab (#76 PR2), and the pages Inbox evidence cites (#76 PR3): the [shelf], and the one open
 * the user started, as a [Session]. [open] is
 * MaterialFiles.open; [save] writes a file to a document the user chose, and [discard] deletes such a document when
 * nothing whole went into it. An export asks where only once the original is here, and its write opens the original
 * again, so a copy dropped while the picker was open, or a process that died meanwhile, still saves. The work runs in
 * [scope], off the main thread in the app. [named] is what the cache knows of a cited Blob, MaterialShelf.named,
 * [held] whether a row still names a Blob, MaterialShelf.observeNamed, and [feed] how much of the Hub's feed the cache
 * holds. A copy pruned is still read by the viewer that has it; a Blob purged at the Hub is closed ([Step.Purged]). A
 * move to another Hub ([moves], as SyncStore counts them) closes whatever is open, a save under way too, and calls none
 * of it gone: nothing was deleted (#179).
 *
 * The handwriting on the document in the viewer comes from [ink], one overlay at a time: that of the page on screen first,
 * then the document's rest, so it is there offline as the document is; over a metered network, or once the copies have no
 * place for more or were cleared, only as pages come on screen.
 */
class MaterialsModel(
    private val shelf: Flow<List<MaterialShelf.Entry>>,
    private val open: (sha256: String, large: Boolean) -> Flow<Opened>,
    private val save: (from: File, to: Uri) -> Unit,
    private val discard: (Uri) -> Unit,
    private val scope: CoroutineScope,
    private val named: (sha256: String) -> MaterialShelf.Named,
    private val held: (sha256: String) -> Flow<Boolean>,
    moves: StateFlow<Int>,
    private val feed: StateFlow<FeedRead> = MutableStateFlow(FeedRead.WHOLE),
    private val ink: InkSource? = null,
) : MaterialActions {
    /** What an open is for. */
    enum class Purpose { View, Export }

    /** Where an open stands, as the screen shows it. */
    sealed interface Step {
        /** The Blob is coming; [progress] is null until its size is known. */
        data class Fetching(val progress: Opened.Progress?) : Step

        /** The copy in the viewer; [attempt] differs for each time it is shown, so the same file shown again draws again. */
        data class Showing(val file: File, val attempt: Int) : Step

        data class Unavailable(val reason: Reason) : Step

        /** Over a metered network, [bytes] were still to come: nothing more comes until the user says yes. */
        data class Large(val bytes: Long) : Step

        /** The original is here: the screen asks where to save it. */
        data object Choosing : Step

        data object Saving : Step

        data object Saved : Step

        data object NotSaved : Step

        /** What the viewer showed is no longer at the Hub, so it is shown no more. */
        data object Purged : Step
    }

    /** What an open is of. */
    sealed interface Subject {
        /** The subject in saved state, as [MaterialActions.chosen] is given it back. */
        val key: String

        /** The file's name, null when there is none to show. */
        val name: String?

        /** A file on the shelf: views what its Material opens, saves its original. */
        data class Shelved(val entry: MaterialShelf.Entry) : Subject {
            override val key: String get() = entry.attachment.id
            override val name: String? get() = entry.attachment.originalFilename
        }

        /**
         * A PDF Blob a citation names, an original or a rendition: views and saves that Blob itself, as [mediaType],
         * the type the cache knows it as; null when it knows none.
         */
        data class Cited(val blob: String, override val name: String?, val mediaType: String? = null) : Subject {
            override val key: String get() = keyOf(blob)

            companion object {
                /** The key of the cited subject of [blob]. */
                fun keyOf(blob: String): String = CITED + blob

                /** The Blob of the cited subject whose key is [key]; null for a shelf file's. */
                fun blobOf(key: String): String? = key.takeIf { it.startsWith(CITED) }?.removePrefix(CITED)
            }
        }
    }

    /** One open; [page] is the page the viewer shows and [ink] the handwriting on it, kept while the same open fetches its copy again. */
    data class Session(val subject: Subject, val purpose: Purpose, val step: Step, val page: Int = 0, val ink: Ink = Ink()) {
        /** An original is on its way to where the user saves it: another open in its place would end the save unsaid. */
        val exporting: Boolean
            get() = purpose == Purpose.Export && (step is Step.Fetching || step == Step.Choosing || step == Step.Saving)

        /** Whether the viewer shows it as [attempt]. */
        fun shownAs(attempt: Int): Boolean = (step as? Step.Showing)?.attempt == attempt
    }

    /** The shelf, followed only while a screen shows it. */
    val entries: StateFlow<List<MaterialShelf.Entry>> = shelf.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptyList())

    private val current = MutableStateFlow<Session?>(null)

    /** The open the user started, null while the list shows. */
    val session: StateFlow<Session?> = current.asStateFlow()

    /**
     * Whether the file open is no longer among the Hub's, as told while a screen shows it: its copy here still opens. One
     * that is only not here again yet, as after an epoch change, is not told of.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val removed: StateFlow<Boolean> = current.map { (it?.subject as? Subject.Shelved)?.entry?.attachment?.id }
        .distinctUntilChanged()
        .flatMapLatest { open ->
            if (open == null) return@flatMapLatest flowOf(false)
            feed.over(shelf) { files, read -> read != FeedRead.AGAIN && files.none { it.attachment.id == open } }
        }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), false)

    /** Guards [running] and the session it sets, so a step that comes as the user closes is not shown after. */
    private val lock = Any()

    private var running: Job? = null

    /** The lookup of a cited Blob's name and type before its open begins; a close or another open stops it. */
    private var naming: Job? = null

    private val attempts = AtomicInteger()

    /** Whether the open already fetched again a copy the viewer found gone: a second loss is told, not fetched again. */
    @Volatile
    private var refetched = false

    /** The Blob the user said yes to fetching over a metered network, kept through a retry or a refetch of that open. */
    @Volatile
    private var largeYes: String? = null

    /** How many times the copies were cleared as the user was asked of a large Blob. */
    @Volatile
    private var clearsAsked = 0L

    init {
        val begun = moves.value
        scope.launch { moves.dropWhile { it == begun }.collect { close() } }
        scope.launch { purgedWhileShown().collect(::closePurged) }
        if (ink != null) scope.launch { followInk(ink) }
    }

    /** A document in the viewer: the Blob shown, and the time it is shown. */
    private data class Document(val pdf: String, val attempt: Int)

    private fun documentOf(session: Session?): Document? {
        if (session == null || session.purpose != Purpose.View) return null
        return (session.step as? Step.Showing)?.let { Document(blobOf(session), it.attempt) }
    }

    /**
     * What is here shows apart from what is fetched: a request to a Hub asleep ends only with its timeout, also when its
     * document was closed, and the next fetch waits for that, so no two run at once. The way to the Hub is followed apart
     * too, so a document does not say meanwhile that its handwriting comes over a metered network.
     */
    private suspend fun followInk(from: InkSource) = coroutineScope {
        val documents = current.map(::documentOf).distinctUntilChanged()
        val route = MutableStateFlow<Told?>(null)
        launch { documents.collectLatest { if (it != null) followWritten(it, from) } }
        if (!campuslife.android.data.Mutants.on("route-waits-for-fetch")) launch { documents.collectLatest { if (it != null) followRoute(it, from, route) } }
        launch { documents.collectLatest { if (it != null) followWanted(it, from, route) } }
    }

    /** The [route] to the Hub, as [document] was told of it. */
    private data class Told(val document: Document, val route: Route)

    private suspend fun followWritten(document: Document, from: InkSource) = coroutineScope {
        launch { of(document) { ink.seen(page) }.distinctUntilChanged().collect { it.forEach(from.seen) } }
        feed.over(from.pages(document.pdf)) { pages, read -> pages to read }.collect { (pages, read) -> rewrite(document, from, pages, read) }
    }

    private suspend fun followRoute(document: Document, from: InkSource, route: MutableStateFlow<Told?>) =
        from.routes.distinctUntilChanged().collect { now ->
            route.value = Told(document, now)
            change(document) { ink, _ -> ink.rerouted(now) }
        }

    private suspend fun followWanted(document: Document, from: InkSource, route: StateFlow<Told?>) {
        if (campuslife.android.data.Mutants.on("route-waits-for-fetch")) kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { followRoute(document, from, route as MutableStateFlow<Told?>) }
        route.first { it?.document == document }
        change(document) { ink, _ -> route.value?.let { ink.rerouted(it.route) } ?: ink }
        while (true) bring(document, from, route, of(document) { ink.wanted(page) }.first())
    }

    /** What [read] finds in the session while it shows [document]. */
    private fun <T : Any> of(document: Document, read: Session.() -> T?): Flow<T> =
        current.mapNotNull { now -> now?.takeIf { documentOf(it) == document }?.read() }

    private fun rewrite(document: Document, from: InkSource, pages: List<WrittenPage>, read: FeedRead) {
        val here = HashMap<String, File>()
        for (layer in pages.flatMap { it.layers }) layer.overlay?.let { sha256 -> from.held(sha256)?.let { here[sha256] = it } }
        change(document) { ink, _ -> ink.rewritten(pages, here, read) }
    }

    /**
     * Fetches the overlay [want] names; whatever comes of it, it is not wanted again by itself, unless the way to the Hub
     * became another while none was found.
     */
    private suspend fun bring(document: Document, from: InkSource, route: StateFlow<Told?>, want: Ink.Want) {
        val over = route.value
        val came = from.fetch(want.overlay, document.pdf, want.aheadSince)
        change(document) { ink, page ->
            when (came) {
                is Overlay.Here -> ink.came(want.overlay, came.file)
                Overlay.TooMuch -> ink.tooMuch(want.overlay)
                is Overlay.Unavailable -> {
                    val now = route.value
                    if (came.reason == Reason.OFFLINE && now != null && now != over) ink.rerouted(now.route) else ink.unavailable(want, came.reason, page)
                }
            }
        }
    }

    private fun change(document: Document, change: (ink: Ink, page: Int) -> Ink) = synchronized(lock) {
        current.update { if (documentOf(it) == document) it!!.copy(ink = change(it.ink, it.page)) else it }
    }

    override fun showInk(shown: Boolean) = synchronized(lock) { current.update { it?.copy(ink = it.ink.copy(shown = shown)) } }

    override fun fetchInk(page: Int) = synchronized(lock) { current.update { it?.copy(ink = it.ink.asked(page)) } }

    override fun inkLost(overlay: File) = synchronized(lock) { current.update { it?.copy(ink = it.ink.lost(overlay)) } }

    /**
     * The Blob the viewer shows, once the Hub purged it: followed whatever screen shows, and only while there is one. Each
     * showing is followed for itself: of a purge and the same Blob shown again right after, only the second may be seen.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun purgedWhileShown(): Flow<String> =
        current.distinctUntilChangedBy { it?.step as? Step.Showing }.flatMapLatest { now ->
            val blob = now?.takeIf { it.step is Step.Showing }?.let(::blobOf) ?: return@flatMapLatest emptyFlow()
            feed.purged(held(blob)).filter { it }.map { blob }
        }

    private fun closePurged(blob: String) {
        synchronized(lock) {
            val now = current.value ?: return
            if (now.step is Step.Showing && blobOf(now) == blob) current.value = now.copy(step = Step.Purged)
        }
    }

    override fun view(entry: MaterialShelf.Entry) {
        if (entry.material is Material.Opens) view(Subject.Shelved(entry))
    }

    /** Opens [subject], a shelf file that opens or a cited Blob, at [page]; nothing while another original is being saved. */
    fun view(subject: Subject, page: Int = 0) = beginUnlessExporting(Session(subject, Purpose.View, Step.Fetching(null), page))

    /**
     * Opens the Blob [cited] names at its page: an Inbox citation (#76 PR3 decision 3), named and typed as the cache
     * knows it once that is read, so a tap before the shelf comes still has its file's name.
     */
    fun cite(cited: Jump.Page) {
        if (exporting()) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val file = named(cited.blob)
            synchronized(lock) {
                if (naming !== coroutineContext.job) return@launch
                naming = null
                view(Subject.Cited(cited.blob, file.name, file.mediaType), cited.page)
            }
        }
        synchronized(lock) {
            naming?.cancel()
            naming = job
        }
        job.start()
    }

    override fun export(subject: Subject) = beginUnlessExporting(Session(subject, Purpose.Export, Step.Fetching(null)))

    /** Looks and begins in one hold of [lock]: a write that begins between the two would be ended unsaid. */
    private fun beginUnlessExporting(session: Session) {
        synchronized(lock) {
            if (exporting()) return
            largeYes = null
            begin(session.copy(ink = inkOf(session)))
        }
    }

    /**
     * The handwriting [session] begins with: a document open already, as another page of it is cited, keeps what was chosen
     * for it. One that did not open keeps the switch alone, and one the Hub purged was closed.
     */
    private fun inkOf(session: Session): Ink {
        val anew = Ink(clears = ink?.clears?.invoke() ?: 0L)
        val same = current.value?.takeIf { it.purpose == Purpose.View && session.purpose == Purpose.View && blobOf(it) == blobOf(session) }
            ?: return anew
        return when (same.step) {
            Step.Purged -> anew
            is Step.Unavailable -> anew.copy(shown = same.ink.shown)
            else -> same.ink.reopened()
        }
    }

    private fun exporting(): Boolean = current.value?.exporting == true

    override fun chosen(subject: String, to: Uri?) {
        val now = current.value
        val ours = now != null && now.purpose == Purpose.Export && now.subject.key == subject
        when {
            to == null -> if (ours) close()
            ours -> write(now!!, to)
            else -> scope.launch {
                val found = subjectOf(subject)
                if (found == null) discard(to) else write(Session(found, Purpose.Export, Step.Fetching(null)), to)
            }
        }
    }

    /**
     * The subject whose key is [key]: a cited Blob, named and typed as the cache knows it, or the shelf file of that
     * Attachment id while the shelf has it.
     */
    private suspend fun subjectOf(key: String): Subject? =
        when (val blob = Subject.Cited.blobOf(key)) {
            null -> shelf.first().firstOrNull { it.attachment.id == key }?.let(Subject::Shelved)
            else -> named(blob).let { Subject.Cited(blob, it.name, it.mediaType) }
        }

    override fun fetchLarge() {
        val now = current.value ?: return
        if (now.step !is Step.Large) return
        largeYes = blobOf(now)
        // A clear since the question took nothing of a document that had seen none before it.
        val since = ink?.clears?.invoke() ?: 0L
        fetch(if (!campuslife.android.data.Mutants.on("clear-while-asked") && now.ink.clears == clearsAsked) now.copy(ink = now.ink.copy(clears = since)) else now)
    }

    override fun retry() {
        val now = current.value ?: return
        begin(now.copy(ink = inkOf(now)))
    }

    override fun close() = synchronized(lock) {
        naming?.cancel()
        naming = null
        running?.cancel()
        running = null
        current.value = null
    }

    override fun lost() {
        val now = current.value ?: return
        if (now.step !is Step.Showing) return
        if (refetched) {
            current.value = now.copy(step = Step.Unavailable(Reason.CLEARED))
        } else {
            refetched = true
            fetch(now)
        }
    }

    /** A viewer on its way out for another open tells of a page of its own, which is not the one to keep. */
    override fun turned(attempt: Int, page: Int) = current.update { if (it?.shownAs(attempt) == true) it.copy(page = page) else it }

    private fun begin(session: Session) {
        synchronized(lock) {
            naming?.cancel()
            naming = null
        }
        refetched = false
        fetch(session)
    }

    private fun blobOf(session: Session): String = when (val subject = session.subject) {
        is Subject.Cited -> subject.blob
        is Subject.Shelved -> when (session.purpose) {
            Purpose.View -> (subject.entry.material as Material.Opens).blob
            Purpose.Export -> subject.entry.attachment.blobSha256
        }
    }

    /** Opens the Blob [session] is for: what opens for viewing, what saves for an export, which then asks where. */
    private fun fetch(session: Session) {
        val blob = blobOf(session)
        start(session) { job ->
            open(blob, largeYes == blob).collect { opened ->
                show(
                    job,
                    when (opened) {
                        is Opened.Progress -> Step.Fetching(opened)
                        is Opened.Unavailable -> Step.Unavailable(opened.reason)
                        is Opened.Large -> {
                            clearsAsked = ink?.clears?.invoke() ?: 0L
                            Step.Large(opened.bytes)
                        }
                        is Opened.Ready -> when (session.purpose) {
                            Purpose.View -> Step.Showing(opened.file, attempts.incrementAndGet())
                            Purpose.Export -> Step.Choosing
                        }
                    },
                )
            }
        }
    }

    /**
     * Writes what [session] saves to [to]: opens it again, with the yes the user gave for this Blob, if any, and writes
     * the copy. A copy gone before it was read is fetched again once, then told as cleared; a large Blob over a
     * metered network asks again. A document written whole is kept whatever comes after. Whatever ends the write
     * short of that, a failure, a question, a cancel or a close, even before it began, deletes the document, so no empty or partial file
     * stays, and the open, if it still shows, says it was not saved.
     */
    private fun write(session: Session, to: Uri) {
        val blob = blobOf(session)
        val begun = AtomicBoolean()
        val writing = start(session) { job ->
            begun.set(true)
            var saved = false
            try {
                var again = true
                var fetchedAgain = false
                while (again) {
                    again = false
                    open(blob, largeYes == blob).collect { opened ->
                        when (opened) {
                            is Opened.Progress -> show(job, Step.Fetching(opened))
                            is Opened.Unavailable -> show(job, Step.Unavailable(opened.reason))
                            is Opened.Large -> show(job, Step.Large(opened.bytes))
                            is Opened.Ready -> {
                                show(job, Step.Saving)
                                val step = written(opened.file, to, fetchedAgain)
                                saved = step == Step.Saved
                                currentCoroutineContext().ensureActive()
                                if (step == null) {
                                    fetchedAgain = true
                                    again = true
                                } else {
                                    show(job, step)
                                }
                            }
                        }
                    }
                }
            } finally {
                if (!saved) {
                    discard(to)
                    interrupted(job)
                }
            }
        }
        // One cancelled before a thread took it up runs none of the above. The caller's thread may be the main one.
        writing.invokeOnCompletion { if (!begun.get()) scope.launch { discard(to) } }
    }

    /** Saved, or why not; null when the copy went before it was read and may be fetched again. */
    private fun written(file: File, to: Uri, fetchedAgain: Boolean): Step? = try {
        save(file, to)
        Step.Saved
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failed: Exception) {
        when {
            file.exists() -> {
                Log.w(TAG, "a material was not saved", failed)
                Step.NotSaved
            }
            fetchedAgain -> Step.Unavailable(Reason.CLEARED)
            else -> null
        }
    }

    /**
     * Runs [body] as the session's one job, in place of the one before. The job starts only once it is [running], so a
     * close from inside it, as a write that calls back, stops it and not the one before.
     */
    private fun start(session: Session, body: suspend (Job) -> Unit): Job {
        val job = synchronized(lock) {
            running?.cancel()
            current.value = session.copy(step = Step.Fetching(null))
            scope.launch(start = CoroutineStart.LAZY) { body(coroutineContext.job) }.also { running = it }
        }
        job.start()
        return job
    }

    /** Says the write of [job] was not saved when it was stopped while its open still shows: not by a close or a new open. */
    private fun interrupted(job: Job) = synchronized(lock) {
        if (running === job && job.isCancelled) current.update { it?.copy(step = Step.NotSaved) }
    }

    /** Shows [step] while [job] is the session's: a step that comes after a close or a new open is dropped. */
    private fun show(job: Job, step: Step) = synchronized(lock) {
        if (job.isActive) current.update { it?.copy(step = step) }
    }

    private companion object {
        const val TAG = "MaterialsModel"
        const val STOP_AFTER_MS = 5_000L

        /** The key of a [Subject.Cited] begins with this; an Attachment id, a UUID, never does. */
        const val CITED = "blob:"
    }
}
