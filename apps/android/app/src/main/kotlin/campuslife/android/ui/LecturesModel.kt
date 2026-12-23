package campuslife.android.ui

import android.net.Uri
import android.os.Bundle
import campuslife.android.data.CardMaker
import campuslife.android.data.FeedRead
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialShelf
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.LectureEvent
import campuslife.android.lectures.LectureList
import campuslife.android.lectures.LecturePhoto
import campuslife.android.lectures.LectureRecording
import campuslife.android.lectures.Next
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.OpensAs
import campuslife.android.lectures.Place
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Slides
import campuslife.android.lectures.Stop
import campuslife.android.lectures.Taken
import campuslife.android.lectures.after
import campuslife.android.lectures.first
import campuslife.android.lectures.holds
import campuslife.android.lectures.next
import campuslife.android.lectures.noteOf
import campuslife.android.lectures.place
import campuslife.android.play.Player
import campuslife.android.play.Speaker
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.ArtifactBody
import campuslife.wire.Jump
import campuslife.wire.Locator
import campuslife.wire.Material
import campuslife.wire.MediaAnchor
import java.io.File
import java.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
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

    /** Opens the page, the slide, the time, the photo or the file [locator] names, or tells why it does not. */
    fun cite(locator: Locator)

    /** Plays [recording] from its start. */
    fun listen(recording: LectureRecording)

    fun see(photo: LecturePhoto)

    /** Sounds on from where the recording open rests; after its end from its start. */
    fun play()

    fun pause()

    /** To [ms] into the file open, sounding or not as it was. */
    fun seek(ms: Long)

    /** Sounds from [ms] into the file open, though it was silent; while this phone records it goes there and says why it does not. */
    fun playFrom(ms: Long)

    /** To [ms] of the recording as a whole, in whichever part of it that is. */
    fun goTo(ms: Long)

    fun readTranscriptAgain()

    /** The document [slide] is in has [pages] pages. */
    fun placed(slide: Place.Slide, pages: Int)

    /** Ends what is told of a citation that did not open. */
    fun dismissRefused()
}

/** Where [locator] opens; null when it names nothing, or a time of a recording, which its session's rows place ([LecturesModel.cite]). */
internal fun opens(locator: Locator): Jump? = Jump.of(locator) { null }

/**
 * "강의" (#179): the lectures as [data] has them, and what is open, which [OpenLecture] is and this alone changes. The text
 * of the note is read when it is first shown and kept while its session is open, so neither a fold, another tab, a copy
 * pruned nor the cache read again takes it from the reader. A purge does, whatever screen shows, and a move to another Hub
 * ([moves], as SyncStore counts them) closes all. [fetch] is MaterialFiles.open; [materials] makes the model
 * that opens this session's files, given the shelf to find them on, and holds how far each came; which one is open and
 * where in it is [open]'s. A recording open is one of its parts at a time, played with [speaker]. [named] is
 * MaterialShelf.named; [cards] makes cards of the note read. The work runs in [scope], off the main thread in the app.
 */
class LecturesModel(
    private val data: Lectures,
    private val fetch: (sha256: String, large: Boolean) -> Flow<Opened>,
    private val named: (sha256: String) -> MaterialShelf.Named,
    private val speaker: Speaker,
    materials: (Flow<List<MaterialShelf.Entry>>) -> MaterialsModel,
    moves: StateFlow<Int>,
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

        /** The Hub purged the note, so its text is not kept. */
        data object Purged : Text
    }

    /** Why what was pressed opened nothing. */
    enum class Refused {
        /** What it names is not among the session's here. */
        NOT_HERE,

        /** None of the recording is here. */
        NO_RECORDING,

        /** Its file does not open now ([OpensAs]). */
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

    /** The lectures; null until they are first read. Followed only while a screen shows them, as [detail] is. */
    val list: StateFlow<LectureList?> = data.observeList().stateIn<LectureList?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** The page of the session open; null while none is, and until it is first read. */
    val detail: StateFlow<LectureDetail?> = details().onEach { it?.let(::settle) }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /**
     * Guards [now] with what goes with it: the material [opener] has open is the one of [now], [player] plays it, and the
     * jobs and the texts are for it.
     */
    private val lock = Any()

    private val reader = ArtifactText(fetch, data::observePurged, scope, lock) { version ->
        now.value?.let { on(LectureEvent.NoteShown(it.session, version)) }
    }

    /** The note of the session open; null while there is none to read. */
    val note: StateFlow<Reading?> get() = reader.reading

    /** The cards of the note read. */
    val making: CardMaking = CardMaking(cards, notes(), clock, scope)

    private val refusal = MutableStateFlow<Refused?>(null)

    val refused: StateFlow<Refused?> = refusal.asStateFlow()

    private val opener: MaterialsModel = materials(details().map { it?.files.orEmpty() })

    /** How far the material open came; null while none is, or the one that was is not found again yet. */
    val material: StateFlow<MaterialsModel.Session?> get() = opener.session

    private val player: Player = Player(
        speaker,
        scope,
        lock,
        object : Player.Owner {
            override fun rests(ms: Long) = rested(ms)

            override fun ended() = partEnded()

            override fun lost() = opener.lost()
        },
    )

    /** How the recording open plays; null while none is. */
    val heard: StateFlow<Player.Heard?> get() = player.heard

    /** Whether this phone records now: nothing plays meanwhile. */
    val recording: StateFlow<Boolean> get() = speaker.recording

    private val spoken = ArtifactText(fetch, data::observePurged, scope, lock)
    private val spokenOf = MutableStateFlow<Spoken?>(null)

    /** What is known of the transcript of the audio file open; null while none is open. */
    val transcript: StateFlow<Spoken?> = spokenOf.asStateFlow()

    /** Its text, when it is of [transcript]'s version. */
    val transcriptText: StateFlow<Reading?> get() = spoken.reading

    /** The Hub now; null until one is known. */
    private val hub: StateFlow<String?> = data.observeHub().stateIn(scope, SharingStarted.Eagerly, null)

    /** The Hub of what a process before this one left open, and whether it is known to be the one now: until then no row is read for it. */
    private var restoredOf: String? = null
    private val ours = MutableStateFlow(true)
    private var naming: Job? = null
    private var counting: Job? = null

    init {
        val begun = moves.value
        scope.launch { moves.dropWhile { it == begun }.collect { forget() } }
        scope.launch { opener.session.collect { hand() } }
        scope.launch { followTranscript() }
    }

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

    /** What is open, for the process after this one ([restore]). */
    fun saved(): Bundle? = synchronized(lock) {
        // What sounds as the window folds is saved where it is, though it does not rest there.
        player.heard.value?.let { rested(it.ms) }
        now.value?.toBundle(of = hub.value ?: restoredOf)
    }

    /** What a process before this one left open; what it shows is found again as the screen reads the rows. */
    fun restore(saved: Bundle) {
        restore(lectureOf(saved), hubOf(saved))
    }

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
            // Opened again before what follows it saw it left, it is no change there, and its rows do not come again.
            detail.value?.takeIf { it.id == lecture.id }?.let(::settle)
        }
    }

    override fun back() = synchronized(lock) { if (now.value?.material != null) close() else leave() }

    override fun leave() {
        synchronized(lock) { if (!saving()) forget() }
    }

    /** Drops all that is open. */
    private fun forget() = synchronized(lock) {
        closing()
        reader.drop()
        making.forgetUndo()
        refusal.value = null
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

    override fun readTranscriptAgain() = spoken.again()

    override fun cite(locator: Locator) {
        val lecture = detail.value
        if (locator is Locator.MediaTime) return citeTime(locator, lecture)
        when (val jump = opens(locator)) {
            is Jump.Page -> cite(jump.blob) { name -> OpenMaterial(Subject.Cited.keyOf(jump.blob), name, Place.Page(jump.page)) }
            is Jump.Slide -> citeFile(jump.blob, Place.Slide(jump.blob, jump.slide))
            is Jump.Picture -> lecture?.photos?.firstOrNull { it.blob == jump.blob }?.let(::see) ?: citeFile(jump.blob, Place.Page(0))
            else -> jump?.let { citeFile(it.blob, Place.Page(0)) }
        }
    }

    /** Plays from the time [cited], of a recording as a whole or of one file; or tells why it does not. */
    private fun citeTime(cited: Locator.MediaTime, lecture: LectureDetail?) {
        val named = (cited.anchor as? MediaAnchor.Capture)?.let { anchor -> lecture?.recordings?.firstOrNull { it.capture == anchor.id } }
        val jump = Jump.of(cited) { named?.recording } as? Jump.Media
        val file = lecture?.files?.firstOrNull { it.attachment.blobSha256 == jump?.blob }
        val held = jump?.let { recordingOf(it.blob) }
        when {
            jump != null && held != null -> hear(jump.blob, jump.offsetMs, held)
            jump != null && file != null && OpensAs.of(file) == OpensAs.SOUND -> hear(file, jump.offsetMs)
            file != null -> refusal.value = Refused.NO_SOUND
            named?.first != null -> refusal.value = Refused.NO_TIME
            else -> refusal.value = Refused.NOT_HERE
        }
    }

    override fun listen(recording: LectureRecording) {
        val first = recording.first
        if (first != null) hear(first, 0, recording) else refusal.value = Refused.NO_RECORDING
    }

    override fun see(photo: LecturePhoto) {
        view(Subject.Cited(photo.blob, null), OpenMaterial(Subject.Cited.keyOf(photo.blob), null, Place.Whole, taken = Taken(photo.at)))
    }

    /** Plays the part [blob] of [of] from [ms]: at once when it is the one open, and else once its file is here. */
    private fun hear(blob: String, ms: Long, of: LectureRecording) = sound(Subject.Cited(blob, null), materialOf(blob, ms, of))

    /** Plays the audio file [file] from [ms]. */
    private fun hear(file: MaterialShelf.Entry, ms: Long) {
        val attachment = file.attachment
        val subject = Subject.Cited(attachment.blobSha256, attachment.originalFilename, attachment.detectedMime)
        sound(subject, OpenMaterial(subject.key, subject.name, Place.Time(ms)))
    }

    private fun sound(subject: Subject, material: OpenMaterial) {
        synchronized(lock) {
            val session = opener.session.value
            val open = session?.step is Step.Showing && session.subject.key == subject.key && now.value?.material?.key == subject.key
            if (!open || player.heard.value == null) return view(subject, material, Playing.Waiting())
            refusal.value = null
            player.playFrom((material.place as Place.Time).ms)
        }
    }

    /** Opens the part [blob] of [of] at [ms], [playing] as it is to. */
    private fun turnTo(blob: String, ms: Long, of: LectureRecording, playing: Playing) =
        view(Subject.Cited(blob, null), materialOf(blob, ms, of), playing)

    private fun materialOf(blob: String, ms: Long, of: LectureRecording) =
        OpenMaterial(Subject.Cited.keyOf(blob), null, Place.Time(ms), taken = Taken(of.at))

    override fun play() {
        synchronized(lock) {
            val blob = playedBlob() ?: return
            val why = (player.heard.value?.playing as? Playing.Paused)?.why
            val of = recordingOf(blob)
            // What follows a gap may be here by now.
            val next = if (why == Stop.GAP) of?.next(blob) else null
            when {
                why == Stop.END && of != null -> listen(of)
                of != null && next is Next.Part -> turnTo(next.blob, 0, of, Playing.Waiting())
                why == Stop.END || why == Stop.GAP -> player.playFrom(0)
                else -> player.play()
            }
        }
    }

    override fun pause() = player.pause()

    override fun seek(ms: Long) {
        player.seek(ms)
    }

    override fun playFrom(ms: Long) = player.playFrom(ms)

    override fun goTo(ms: Long) {
        synchronized(lock) {
            val blob = playedBlob() ?: return
            val of = recordingOf(blob) ?: return
            val at = of.place(ms) ?: return player.nowhere()
            if (at.blob == blob) return seek(at.offsetMs)
            val rests = player.heard.value?.playing is Playing.Silent
            turnTo(at.blob, at.offsetMs, of, if (rests) Playing.Paused() else Playing.Waiting())
        }
    }

    /** The screen went from what plays (#179 decision 4): to the back, or to another destination. */
    fun hush() = player.stop(Stop.AWAY)

    private fun rested(ms: Long) {
        now.value?.material?.let { on(LectureEvent.Rested(it.key, ms)) }
    }

    /** Holding [lock]: it goes on into the next part, or stops and says why (#179 decision 4). */
    private fun partEnded() {
        val blob = playedBlob() ?: return
        val of = recordingOf(blob)
        // Nothing follows a file; and of a recording whose rows are not here nothing tells.
        val next = of?.next(blob) ?: if (now.value?.material?.taken == null) Next.End else Next.Unknown
        player.ended(next)
        if (of != null && next is Next.Part) turnTo(next.blob, 0, of, Playing.Waiting(goingOn = true))
    }

    /** The audio file open; null while none is. */
    private fun playedBlob(): String? = playedOf(now.value)

    private fun playedOf(open: OpenLecture?): String? =
        open?.material?.takeIf { it.place is Place.Time }?.let { Subject.Cited.blobOf(it.key) }

    private fun recordingOf(blob: String): LectureRecording? = detail.value?.recordings?.firstOrNull { it.holds(blob) }

    /** Holding [lock]: [player] is given the file the material open came as, or told that there is none. */
    private fun hand() {
        synchronized(lock) {
            val session = opener.session.value
            when (val step = session?.takeIf { it.purpose == Purpose.View && playedBlob() != null }?.step) {
                is Step.Showing -> player.load(step.file, step.attempt)
                is Step.Unavailable -> player.notHere()
                is Step.Large -> player.questioned()
                is Step.Fetching -> Unit
                else -> player.drop()
            }
        }
    }

    /**
     * Reads the transcript of the audio file open, as soon as there is one. One made anew does not replace the one read,
     * as with the note, until it is opened again; after a purge what is left is read.
     */
    private suspend fun followTranscript() {
        now.map { playedOf(it) }.distinctUntilChanged().collectLatest { blob ->
            spoken.drop()
            spokenOf.value = null
            if (blob == null) return@collectLatest
            val purged = spoken.reading.map { it?.step == Text.Purged }.distinctUntilChanged()
            combine(data.observeTranscript(blob), purged) { found, _ -> found }.collect { (version, read) ->
                synchronized(lock) {
                    val reads = spoken.reading.value?.takeIf { it.step != Text.Purged }?.version ?: version
                    if (reads != null) spoken.bring(reads)
                    spokenOf.value = Spoken(blob, reads, read)
                }
            }
        }
    }

    override fun dismissRefused() {
        refusal.value = null
    }

    override fun view(entry: MaterialShelf.Entry) {
        view(entry, Place.Page(0))
    }

    /** Opens [entry] as what it is here, a document at [place]. */
    private fun view(entry: MaterialShelf.Entry, place: Place) {
        val attachment = entry.attachment
        when (OpensAs.of(entry)) {
            OpensAs.PAGES -> view(Subject.Shelved(entry), OpenMaterial(attachment.id, attachment.originalFilename, place))
            OpensAs.SOUND -> hear(entry, 0)
            OpensAs.PICTURE -> Subject.Cited(attachment.blobSha256, attachment.originalFilename, attachment.detectedMime)
                .let { view(it, OpenMaterial(it.key, it.name, Place.Whole)) }
            null -> refusal.value = Refused.NOT_OPENING
        }
    }

    override fun export(subject: Subject) {
        synchronized(lock) {
            if (saving() || now.value == null) return
            player.pause()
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

    override fun fetchLarge() = synchronized(lock) {
        player.agreed()
        opener.fetchLarge()
    }

    override fun retry() {
        synchronized(lock) {
            val was = player.heard.value
            if (was?.playing == Playing.Paused(Stop.NEXT)) player.goOn()
            // A purge took the player with the file.
            val place = now.value?.material?.place
            if (was == null && place is Place.Time) player.begin(place.ms, Playing.Paused())
            opener.retry()
        }
    }

    override fun lost() = opener.lost()

    override fun showInk(shown: Boolean) = opener.showInk(shown)

    override fun fetchInk(page: Int) = opener.fetchInk(page)

    override fun inkLost(overlay: File) = opener.inkLost(overlay)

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
            opener.turned(attempt, page)
        }
    }

    private fun on(event: LectureEvent) = now.update { it.after(event) }

    /** An original is on its way to where the user saves it, and stays until that is told. */
    private fun saving(): Boolean = opener.session.value?.exporting == true

    /** Holding [lock]. */
    private fun closing() {
        naming?.cancel()
        counting?.cancel()
        player.drop()
        opener.close()
    }

    /** What the rows [found] bring to what is open: its note to read, and the material a process before had open. */
    private fun settle(found: LectureDetail) {
        synchronized(lock) {
            val open = now.value?.takeIf { it.session == found.id } ?: return
            noteOf(open, found)?.let(reader::bring)
            // What is left of a lecture deleted plays no more: its page says that it is.
            val deleted = found.lecture == null && !found.trashed && found.read == FeedRead.WHOLE
            if (deleted && open.material?.place is Place.Time && !saving()) return close()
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
        if (entry != null) view(entry, place) else refusal.value = Refused.NOT_HERE
    }

    /**
     * Opens [subject] as [material] has it: one a process before had open keeps all that was known of it, and a recording
     * among them rests, as [playing] is.
     */
    private fun view(subject: Subject, material: OpenMaterial, playing: Playing = Playing.Paused()) {
        synchronized(lock) {
            if (saving() || now.value == null) return
            naming?.cancel()
            refusal.value = null
            on(LectureEvent.MaterialOpened(material))
            val place = material.place
            if (place is Place.Time) player.begin(place.ms, playing) else player.drop()
            opener.view(subject, (place as? Place.InPages)?.likely ?: 0)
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
        val read = (ArtifactText.bodyOf(file) as? Text.Shown)?.body ?: return null
        return read.blocks.flatMap { it.refs }.filterIsInstance<Locator.Slide>().filter { it.blob == deck }.maxOfOrNull { it.slide }
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L
        const val COUNTS_IN_MS = 5_000L
    }
}
