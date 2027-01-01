package campuslife.android.ui

import android.net.Uri
import android.os.Bundle
import campuslife.android.data.CardMaker
import campuslife.android.data.FeedRead
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialFiles.Opened
import campuslife.android.data.MaterialFiles.Reason
import campuslife.android.data.MaterialShelf
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.LectureEvent
import campuslife.android.lectures.LectureList
import campuslife.android.lectures.LecturePhoto
import campuslife.android.lectures.LectureRecording
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Place
import campuslife.android.lectures.after
import campuslife.android.lectures.noteOf
import campuslife.android.play.Player
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.ArtifactBody
import campuslife.wire.Locator
import java.io.File
import java.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What pressing on "강의" asks for, beside what is done with the evidence that is open ([EvidenceActions]). */
interface LectureActions : EvidenceActions {
    fun open(lecture: Lecture)

    /** Closes the material, then the session. */
    fun back()

    /** Back to the lectures, whatever is open. */
    fun leave()

    /** Shows [version] of the note; with null the latest, when that is not the one read ([LectureDetail.latestAfter]). */
    fun read(version: NoteVersion?)

    /** Fetches the text of the note again. */
    fun readAgain()
}

/**
 * "강의" (#179): the lectures as [data] has them, and what is open, which [OpenLecture] is and this alone changes: its
 * material as [EvidenceModel] says, which opens it and plays a recording at the app's [player]. The text
 * of the note is read when it is first shown and kept while its session is open, so neither a fold, another tab, a copy
 * pruned nor the cache read again takes it from the reader. A purge does, whatever screen shows. [fetch] is
 * MaterialFiles.open; [materials] makes the model
 * that opens this session's files, given the shelf to find them on. [named] is MaterialShelf.named; [cards] makes cards of
 * the note read. The work runs in [scope], off the main thread in the app.
 */
class LecturesModel(
    private val data: Lectures,
    private val fetch: (sha256: String, large: Boolean) -> Flow<Opened>,
    private val named: (sha256: String) -> MaterialShelf.Named,
    player: Player,
    materials: (Flow<List<MaterialShelf.Entry>>) -> MaterialsModel,
    cards: CardMaker,
    clock: Clock,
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

        /** The note was purged, so its text is not kept. */
        data object Purged : Text
    }

    /** Why what was pressed opened nothing. */
    enum class Refused {
        /** What it names is not here, and the feed not read to its end: it may come yet (D40). */
        NOT_HERE,

        /** What it names is not among the session's, or not here at all where it is cited elsewhere. */
        GONE,

        /** None of the recording is here. */
        NO_RECORDING,

        /** Its file does not open now ([campuslife.android.lectures.OpensAs]). */
        NOT_OPENING,

        /** Its recording is here, and has no such time: the part it was in was purged, or its timeline does not tell. */
        NO_TIME,

        /** It is a time in a file that is no sound, as a subtitle's. */
        NO_SOUND,
    }

    /** The transcript of the audio file [blob]: the [version] read, null when there is none in as much of the feed as [read]. */
    data class Spoken(val blob: String, val version: NoteVersion?, val read: FeedRead)

    private val now = MutableStateFlow<OpenLecture?>(null)

    /** What is open; null while the lectures are listed. */
    val open: StateFlow<OpenLecture?> = now.asStateFlow()

    /** Whether what is open is known to be of the owner now ([restoredOf]): until then no row is read for it. */
    private val ours = MutableStateFlow(true)

    /** The lectures; null until they are first read. Followed only while a screen shows them, as [detail] is. */
    val list: StateFlow<LectureList?> = data.observeList().stateIn<LectureList?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** The page of the session open; null while none is, and until it is first read. */
    val detail: StateFlow<LectureDetail?> = details().onEach { it?.let(::settle) }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** Guards [now] with what goes with it: the note's text is for it, and what [evidence] has open is its material. */
    private val lock = player.lock

    private val reader = ArtifactText(fetch, data::observePurged, scope, lock) { version ->
        now.value?.let { on(LectureEvent.NoteShown(it.session, version)) }
    }

    /** The note of the session open; null while there is none to read. */
    val note: StateFlow<Reading?> get() = reader.reading

    /** The cards of the note read. */
    val making: CardMaking = CardMaking(cards, notes(), ::isOpen, clock, scope)

    /** The material open and what plays: [OpenLecture.material] is where it is kept, and [evidence] alone changes that. */
    internal val evidence: EvidenceModel = EvidenceModel(
        detail,
        object : EvidenceModel.Kept {
            override val takes: Boolean get() = now.value != null
            override val material: OpenMaterial? get() = now.value?.material
            override val materials: Flow<OpenMaterial?> = now.map { it?.material }

            override fun on(event: LectureEvent.OfMaterial) = this@LecturesModel.on(event)
        },
        data,
        fetch,
        named,
        materials(details().map { it?.files.orEmpty() }),
        player,
        scope,
    )

    val refused: StateFlow<Refused?> get() = evidence.refused

    /** How far the material open came; null while none is, or the one that was is not found again yet. */
    val material: StateFlow<MaterialsModel.Session?> get() = evidence.material

    /** How the recording open plays; null while none is. */
    val heard: StateFlow<Player.Heard?> get() = evidence.heard

    /** Whether this phone records now: nothing plays meanwhile. */
    val recording: StateFlow<Boolean> get() = evidence.recording

    /** What is known of the transcript of the audio file open; null while none is open. */
    val transcript: StateFlow<Spoken?> get() = evidence.transcript

    /** Its text, when it is of [transcript]'s version. */
    val transcriptText: StateFlow<Reading?> get() = evidence.transcriptText

    /** The owner's hub_id; null until it is read. */
    private val hub: StateFlow<String?> = data.observeHub().stateIn(scope, SharingStarted.Eagerly, null)

    /** The hub_id of what a process before this one left open. */
    private var restoredOf: String? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun details(): Flow<LectureDetail?> =
        now.map { it?.session }.distinctUntilChanged().flatMapLatest { session ->
            if (session == null) flowOf(null) else ours.filter { it }.take(1).flatMapLatest { data.observe(session) }
        }

    /** The note read, once its text is here. */
    private fun notes(): Flow<CardMaker.Note?> = combine(now, reader.reading) { open, read ->
        val body = (read?.step as? Text.Shown)?.body
        if (open == null || body == null) null else Triple(read.version.id, open.session, body)
    }.distinctUntilChanged().map { note -> note?.let { (id, session, body) -> CardMaker.Note(id, session, body.blocks.map { it.json }) } }

    /** Whether [note] is of the lecture open now, and of no other version than the one read there, if one is yet. */
    private fun isOpen(note: CardMaker.Note): Boolean =
        now.value?.let { it.session == note.session && (it.note == null || it.note.id == note.id) } ?: false

    /** What is open, for the process after this one ([restore]). */
    fun saved(): Bundle? = synchronized(lock) {
        evidence.keepPlace()
        now.value?.toBundle(of = hub.value ?: restoredOf)
    }

    /** What a process before this one left open; what it shows is found again as the screen reads the rows. */
    fun restore(saved: Bundle) {
        restore(lectureOf(saved), hubOf(saved))
    }

    /**
     * [saved] was open on the lectures of the owner whose hub_id is [of]. With another one now, as after a damaged database was
     * moved aside, it is dropped ([forget]): the rows now do not have it, and not because it was deleted.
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
            if (evidence.saving()) return
            leave()
            on(LectureEvent.Opened(lecture.id, lecture.title))
            // Opened again before what follows it saw it left, it is no change there, and its rows do not come again.
            detail.value?.takeIf { it.id == lecture.id }?.let(::settle)
        }
    }

    override fun back() = synchronized(lock) { if (now.value?.material != null) close() else leave() }

    override fun leave() {
        synchronized(lock) { if (!evidence.saving()) forget() }
    }

    /** Leaves the lecture open when it is not [here] any more: its title is the user's. */
    fun forgetGone(here: (lectureId: String) -> Boolean) {
        val gone = now.value?.session?.takeIf { !here(it) } ?: return
        synchronized(lock) { if (now.value?.session == gone) leave() }
    }

    /** Drops all that is open. */
    private fun forget() = synchronized(lock) {
        evidence.drop()
        reader.drop()
        making.forgetUndo()
        on(LectureEvent.Left)
    }

    override fun read(version: NoteVersion?) {
        synchronized(lock) {
            if (now.value == null) return
            val chosen = version ?: latest() ?: return
            on(LectureEvent.NoteChosen(chosen))
            reader.bring(chosen)
        }
    }

    /** Holding [lock]: what "the latest note" is now, for the one read. */
    private fun latest(): NoteVersion? {
        val open = now.value ?: return null
        val read = open.note ?: return null
        return detail.value?.takeIf { it.id == open.session }?.latestAfter(read, purged = note.value == Reading(read, Text.Purged))
    }

    override fun readAgain() = reader.again()

    override fun cite(locator: Locator) = evidence.cite(locator)

    override fun listen(recording: LectureRecording) = evidence.listen(recording)

    override fun see(photo: LecturePhoto) = evidence.see(photo)

    override fun play() = evidence.play()

    override fun pause() = evidence.pause()

    override fun seek(ms: Long) = evidence.seek(ms)

    override fun playFrom(ms: Long) = evidence.playFrom(ms)

    override fun goTo(ms: Long) = evidence.goTo(ms)

    override fun readTranscriptAgain() = evidence.readTranscriptAgain()

    override fun placed(place: Place.InPages, pages: Int) = evidence.placed(place, pages)

    override fun dismissRefused() = evidence.dismissRefused()

    override fun view(entry: MaterialShelf.Entry) = evidence.view(entry)

    override fun export(subject: Subject) = evidence.export(subject)

    override fun chosen(subject: String, to: Uri?) = evidence.chosen(subject, to)

    override fun fetchLarge() = evidence.fetchLarge()

    override fun retry() = evidence.retry()

    override fun close() = evidence.close()

    override fun lost() = evidence.lost()

    override fun turned(attempt: Int, page: Int) = evidence.turned(attempt, page)

    override fun drawingEnded(attempt: Int, page: Int?) = evidence.drawingEnded(attempt, page)

    override fun drawAgain() = evidence.drawAgain()

    override fun showInk(shown: Boolean) = evidence.showInk(shown)

    override fun fetchInk(page: Int) = evidence.fetchInk(page)

    override fun inkLost(overlay: File) = evidence.inkLost(overlay)

    /** Another destination is shown: what plays here stops ([EvidenceModel.hush]). */
    fun hush() = evidence.hush()

    private fun on(event: LectureEvent) = now.update { it.after(event) }

    /** What the rows [found] bring to what is open: its note to read, and the material a process before had open. */
    private fun settle(found: LectureDetail) {
        synchronized(lock) {
            val open = now.value?.takeIf { it.session == found.id } ?: return
            noteOf(open, found)?.let(reader::bring)
            // What is left of a lecture deleted plays no more: its page says that it is.
            val deleted = found.lecture == null && !found.trashed && found.read == FeedRead.WHOLE
            evidence.settle(found, deleted)
        }
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L
    }
}
