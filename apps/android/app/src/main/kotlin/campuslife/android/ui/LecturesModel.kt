package campuslife.android.ui

import android.net.Uri
import android.os.Bundle
import android.util.Log
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialShelf
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.LectureEvent
import campuslife.android.lectures.LectureList
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.lectures.Slides
import campuslife.android.lectures.after
import campuslife.android.lectures.noteOf
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.ArtifactBody
import campuslife.wire.Jump
import campuslife.wire.Locator
import campuslife.wire.Material
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What pressing on "강의" asks for, beside what is done with a material that is open ([MaterialActions]). */
interface LectureActions : MaterialActions {
    fun open(lecture: Lecture)

    /** Closes the material, then the session. */
    fun back()

    /** Back to the lectures, whatever is open. */
    fun leave()

    /** Shows [version] of the note; with null the latest, when that is not the one read ([LectureDetail.latestAfter]). */
    fun read(version: NoteVersion?)

    /** Fetches the text of the note again. */
    fun readAgain()

    /** Opens the page, the slide or the file [locator] names, and nothing for another kind ([opens]). */
    fun cite(locator: Locator)

    /** The document [slide] is in has [pages] pages. */
    fun placed(slide: Place.Slide, pages: Int)

    /** Ends what is told of a citation that did not open. */
    fun dismissRefused()
}

/** Where [locator] opens among the materials; null when it is a place in a recording or a photo, or names nothing. */
internal fun opens(locator: Locator): Jump? = when (val jump = Jump.of(locator) { null }) {
    is Jump.Page, is Jump.Slide, is Jump.Document -> jump
    is Jump.Media, is Jump.Picture, null -> null
}

/**
 * "강의" (#179): the lectures as [data] has them, and what is open, which [OpenLecture] is and this alone changes. The text
 * of the note is read when it is first shown and kept while its session is open, so neither a fold, another tab, a copy
 * pruned nor the cache read again takes it from the reader. A purge does, whatever screen shows, and a move to another Hub
 * ([moves], as SyncStore counts them) closes all. [fetch] is MaterialFiles.open; [materials] makes the model
 * that opens this session's files, given the shelf to find them on, and holds how far each came; which one is open and
 * where in it is [open]'s. [named] is MaterialShelf.named. The work runs in [scope], off the main thread in the app.
 */
class LecturesModel(
    private val data: Lectures,
    private val fetch: (sha256: String, large: Boolean) -> Flow<Opened>,
    private val named: (sha256: String) -> MaterialShelf.Named,
    materials: (Flow<List<MaterialShelf.Entry>>) -> MaterialsModel,
    moves: StateFlow<Int>,
    private val scope: CoroutineScope,
) : LectureActions {
    /** The text of [version], as far as it came. */
    data class Reading(val version: NoteVersion, val step: Text)

    sealed interface Text {
        data class Coming(val progress: Opened.Progress?) : Text

        data class Shown(val body: ArtifactBody) : Text

        data class Unavailable(val reason: Reason) : Text

        /** The bytes are here and are no note this build reads. */
        data object Unreadable : Text

        /** The Hub purged the note, so its text is not kept. */
        data object Purged : Text
    }

    /** A citation whose file does not open, and what it is here ([material]); null when it is not among the session's. */
    data class Refused(val material: Material?)

    private val now = MutableStateFlow<OpenLecture?>(null)

    /** What is open; null while the lectures are listed. */
    val open: StateFlow<OpenLecture?> = now.asStateFlow()

    /** The lectures; null until they are first read. Followed only while a screen shows them, as [detail] is. */
    val list: StateFlow<LectureList?> = data.observeList().stateIn<LectureList?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** The page of the session open; null while none is, and until it is first read. */
    val detail: StateFlow<LectureDetail?> = details().onEach { it?.let(::settle) }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    private val reading = MutableStateFlow<Reading?>(null)

    /** The note of the session open; null while there is none to read. */
    val note: StateFlow<Reading?> = reading.asStateFlow()

    private val refusal = MutableStateFlow<Refused?>(null)

    val refused: StateFlow<Refused?> = refusal.asStateFlow()

    private val opener: MaterialsModel = materials(details().map { it?.files.orEmpty() })

    /** How far the material open came; null while none is, or the one that was is not found again yet. */
    val material: StateFlow<MaterialsModel.Session?> get() = opener.session

    /** Guards [now] with what goes with it: the material [opener] has open is the one of [now], and these jobs are for it. */
    private val lock = Any()
    private val hub: StateFlow<String?> = data.observeHub().stateIn(scope, SharingStarted.Eagerly, null)

    /** The Hub of what a process before this one left open, and whether it is known to be the one now: until then no row is read for it. */
    private var restoredOf: String? = null
    private val ours = MutableStateFlow(true)
    private var fetching: Job? = null
    private var naming: Job? = null
    private var counting: Job? = null

    init {
        val begun = moves.value
        scope.launch { moves.dropWhile { it == begun }.collect { forget() } }
        scope.launch { readPurged().collect { (version, purged) -> judge(version, purged) } }
    }

    /** The note being read and whether the Hub purged it: followed whatever screen shows, and only while there is one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun readPurged(): Flow<Pair<NoteVersion, Boolean>> =
        reading.map { it?.version }.distinctUntilChanged()
            .flatMapLatest { version -> if (version == null) emptyFlow() else data.observePurged(version).map { version to it } }

    /** Drops the text of [version] once it is [purged]; and reads it again if the Hub has it after all, as restored. */
    private fun judge(version: NoteVersion, purged: Boolean) {
        synchronized(lock) {
            val now = reading.value?.takeIf { it.version == version } ?: return
            if (purged) {
                fetching?.cancel()
                reading.value = Reading(version, Text.Purged)
            } else if (now.step == Text.Purged) {
                load(version)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun details(): Flow<LectureDetail?> =
        now.map { it?.session }.distinctUntilChanged().flatMapLatest { session ->
            if (session == null) flowOf(null) else ours.filter { it }.take(1).flatMapLatest { data.observe(session) }
        }

    /** What is open, for the process after this one ([restore]). */
    fun saved(): Bundle? = synchronized(lock) { now.value?.toBundle(of = hub.value ?: restoredOf) }

    /** What a process before this one left open; what it shows is found again as the screen reads the rows. */
    fun restore(saved: Bundle) = restore(lectureOf(saved), hubOf(saved))

    /**
     * [saved] was open on the lectures of the Hub [of]. With another one now it is dropped, as a move in this process
     * drops what is open ([forget]): the Hub now does not have it, and not because it was deleted.
     */
    internal fun restore(saved: OpenLecture?, of: String? = null) {
        synchronized(lock) {
            restoredOf = of
            ours.value = of == null
            now.value = saved
        }
        if (of == null) return
        scope.launch {
            if (data.observeHub().first() != of) forget()
            ours.value = true
        }
    }

    override fun open(lecture: Lecture) {
        synchronized(lock) {
            if (saving()) return
            leave()
            on(LectureEvent.Opened(lecture.id, lecture.title))
        }
    }

    override fun back() = synchronized(lock) { if (now.value?.material != null) close() else leave() }

    override fun leave() {
        synchronized(lock) { if (!saving()) forget() }
    }

    /** Drops all that is open. */
    private fun forget() = synchronized(lock) {
        closing()
        fetching?.cancel()
        reading.value = null
        refusal.value = null
        on(LectureEvent.Left)
    }

    override fun read(version: NoteVersion?) {
        synchronized(lock) {
            if (now.value == null) return
            val chosen = version ?: latest() ?: return
            on(LectureEvent.NoteChosen(chosen))
            bring(chosen)
        }
    }

    /** Holding [lock]: what "the latest note" is now, for the one read. */
    private fun latest(): NoteVersion? {
        val open = now.value ?: return null
        val read = open.note ?: return null
        return detail.value?.takeIf { it.id == open.session }?.latestAfter(read, purged = reading.value == Reading(read, Text.Purged))
    }

    override fun readAgain() = synchronized(lock) { reading.value?.let { load(it.version) } ?: Unit }

    override fun cite(locator: Locator) {
        when (val jump = opens(locator)) {
            is Jump.Page -> cite(jump.blob) { name -> OpenMaterial(Subject.Cited.keyOf(jump.blob), name, Place.Page(jump.page)) }
            is Jump.Slide -> citeFile(jump.blob, Place.Slide(jump.blob, jump.slide))
            else -> jump?.let { citeFile(it.blob, Place.Page(0)) }
        }
    }

    override fun dismissRefused() {
        refusal.value = null
    }

    override fun view(entry: MaterialShelf.Entry) = view(Subject.Shelved(entry), Place.Page(0))

    override fun export(subject: Subject) {
        synchronized(lock) {
            if (saving() || now.value == null) return
            naming?.cancel()
            val shown = now.value?.material?.takeIf { it.key == subject.key }
            on(LectureEvent.MaterialOpened(shown ?: OpenMaterial(subject.key, subject.name)))
            opener.export(subject)
        }
    }

    /** A save the user gave up closes its material, as it does wherever else one is saved. */
    override fun chosen(subject: String, to: Uri?) = synchronized(lock) {
        val ours = opener.session.value?.let { it.purpose == Purpose.Export && it.subject.key == subject } == true
        if (to != null) opener.chosen(subject, to) else if (ours) close()
    }

    override fun fetchLarge() = opener.fetchLarge()

    override fun retry() = opener.retry()

    override fun lost() = opener.lost()

    override fun close() = synchronized(lock) {
        closing()
        on(LectureEvent.MaterialClosed)
    }

    override fun placed(slide: Place.Slide, pages: Int) = on(LectureEvent.SlidePlaced(slide, pages))

    /** A viewer on its way out for another open tells of the page it had, which is not the one to show. */
    override fun turned(attempt: Int, page: Int) {
        synchronized(lock) {
            val shown = opener.session.value?.takeIf { it.shownAs(attempt) } ?: return
            on(LectureEvent.Turned(shown.subject.key, page))
        }
    }

    private fun on(event: LectureEvent) = now.update { it.after(event) }

    /** An original is on its way to where the user saves it, and stays until that is told. */
    private fun saving(): Boolean = opener.session.value?.exporting == true

    /** Holding [lock]. */
    private fun closing() {
        naming?.cancel()
        counting?.cancel()
        opener.close()
    }

    /** What the rows [found] bring to what is open: its note to read, and the material a process before had open. */
    private fun settle(found: LectureDetail) {
        synchronized(lock) {
            val open = now.value?.takeIf { it.session == found.id } ?: return
            noteOf(open, found)?.let(::bring)
            val material = open.material?.takeIf { opener.session.value == null && naming?.isActive != true } ?: return
            when (val blob = Subject.Cited.blobOf(material.key)) {
                null -> found.files.firstOrNull { it.attachment.id == material.key && it.material is Material.Opens }
                    ?.let { view(Subject.Shelved(it), material) }
                else -> cite(blob) { material }
            }
        }
    }

    /** Opens the PDF Blob [blob] a citation names, itself, once its file's name is read, as [material] has it of that name. */
    private fun cite(blob: String, material: (name: String?) -> OpenMaterial) {
        synchronized(lock) {
            // Not only when the name came: the original may be saved by then, and its saying so be covered.
            if (saving()) return
            naming?.cancel()
            naming = scope.launch(start = CoroutineStart.LAZY) {
                val job = coroutineContext.job
                val file = named(blob)
                synchronized(lock) {
                    if (naming !== job || !job.isActive) return@launch
                    naming = null
                    view(Subject.Cited(blob, file.name, file.mediaType), material(file.name))
                }
            }.also { it.start() }
        }
    }

    /** Opens the file of the session whose Blob is [blob] as its row does, or tells why it does not. */
    private fun citeFile(blob: String, place: Place) {
        val entry = detail.value?.files?.firstOrNull { it.attachment.blobSha256 == blob }
        if (entry?.material is Material.Opens) view(Subject.Shelved(entry), place) else refusal.value = Refused(entry?.material)
    }

    private fun view(subject: Subject, place: Place) = view(subject, OpenMaterial(subject.key, subject.name, place))

    /** Opens [subject] as [material] has it: one a process before had open keeps all that was known of it. */
    private fun view(subject: Subject, material: OpenMaterial) {
        synchronized(lock) {
            if (saving() || now.value == null) return
            naming?.cancel()
            refusal.value = null
            on(LectureEvent.MaterialOpened(material))
            opener.view(subject)
            val place = material.place
            if (place is Place.Slide && place.counted == null) count(place.deck)
        }
    }

    /** Counts the slides of [deck], in no more than [COUNTS_IN_MS]: past it the deck opens at its start, as with none counted. */
    private fun count(deck: String) {
        counting?.cancel()
        counting = scope.launch {
            val slides = withTimeoutOrNull(COUNTS_IN_MS) { slidesOf(deck) }
            on(LectureEvent.Counted(deck, Slides(slides)))
        }
    }

    /** The greatest slide the current extraction of [deck] cites (D37), as the feed does not give the count; null without one. */
    private suspend fun slidesOf(deck: String): Long? {
        val body = data.extractionOf(deck) ?: return null
        val file = (fetch(body, false).firstOrNull { it !is Opened.Progress } as? Opened.Ready)?.file ?: return null
        val read = (bodyOf(file) as? Text.Shown)?.body ?: return null
        return read.blocks.flatMap { it.refs }.filterIsInstance<Locator.Slide>().filter { it.blob == deck }.maxOfOrNull { it.slide }
    }

    /** Holding [lock]: reads [version], unless it is the one read already or that did not come. */
    private fun bring(version: NoteVersion) {
        if (reading.value?.version != version) load(version)
    }

    /** Holding [lock]. A copy gone before it was read is fetched again once, as MaterialFiles' Ready says. */
    private fun load(version: NoteVersion) {
        val session = now.value?.session ?: return
        fetching?.cancel()
        reading.value = Reading(version, Text.Coming(null))
        fetching = scope.launch(start = CoroutineStart.LAZY) {
            val job = coroutineContext.job
            repeat(2) { again ->
                var gone = false
                fetch(version.body, false).collect { opened ->
                    val text = when (opened) {
                        is Opened.Progress -> Text.Coming(opened)
                        is Opened.Unavailable -> Text.Unavailable(opened.reason)
                        // No note is near the size that is asked about: ArtifactBody would not read it.
                        is Opened.Large -> Text.Unreadable
                        is Opened.Ready -> bodyOf(opened.file)
                    }
                    gone = text == null
                    if (text != null) show(job, session, version, text)
                }
                if (!gone) return@launch
                if (again == 1) show(job, session, version, Text.Unavailable(Reason.CLEARED))
            }
        }.also { it.start() }
    }

    /** Shows [text] while [job] is the one that reads: one that comes after another note or session was opened is dropped. */
    private fun show(job: Job, session: String, version: NoteVersion, text: Text) {
        synchronized(lock) {
            if (!job.isActive) return
            reading.value = Reading(version, text)
            if (text is Text.Shown) on(LectureEvent.NoteShown(session, version))
        }
    }

    /** The Artifact body [file] holds; null when the file went before it was read. */
    private fun bodyOf(file: File): Text? = try {
        Text.Shown(file.inputStream().use(ArtifactBody::read))
    } catch (gone: IOException) {
        null
    } catch (unreadable: IllegalArgumentException) {
        // Not the exception itself: what it says may quote the body.
        Log.w(TAG, "an Artifact body cannot be read: ${unreadable.javaClass.simpleName}")
        Text.Unreadable
    }

    private companion object {
        const val TAG = "LecturesModel"
        const val STOP_AFTER_MS = 5_000L
        const val COUNTS_IN_MS = 5_000L
    }
}
