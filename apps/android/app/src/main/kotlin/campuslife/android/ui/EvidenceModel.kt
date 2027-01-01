package campuslife.android.ui

import android.net.Uri
import campuslife.android.data.FeedRead
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialFiles.Opened
import campuslife.android.data.MaterialShelf
import campuslife.android.data.shownName
import campuslife.android.lectures.Citable
import campuslife.android.lectures.Drawing
import campuslife.android.lectures.LectureEvent
import campuslife.android.lectures.LecturePhoto
import campuslife.android.lectures.LectureRecording
import campuslife.android.lectures.Next
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.OpensAs
import campuslife.android.lectures.Place
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Slides
import campuslife.android.lectures.Stop
import campuslife.android.lectures.Taken
import campuslife.android.lectures.first
import campuslife.android.lectures.holds
import campuslife.android.lectures.isSharedText
import campuslife.android.lectures.next
import campuslife.android.lectures.place
import campuslife.android.play.Player
import campuslife.android.ui.LecturesModel.Reading
import campuslife.android.ui.LecturesModel.Refused
import campuslife.android.ui.LecturesModel.Spoken
import campuslife.android.ui.LecturesModel.Text
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.Jump
import campuslife.wire.Locator
import campuslife.wire.Material
import campuslife.wire.MediaAnchor
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What is done with evidence, wherever it is cited: a page, a slide, a time of a recording, a photo or a file. */
interface EvidenceActions : MaterialActions {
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

    /** The document that [place], cited, is in has [pages] pages, one at least. */
    fun placed(place: Place.InPages, pages: Int)

    /** What draws the document shown as [attempt] ended, with its page [page], from 0, or null when no page is known to have ended it. */
    fun drawingEnded(attempt: Int, page: Int?)

    /** Draws the document open again, but for the pages that ended what drew it. */
    fun drawAgain()

    /** Ends what is told of a citation that did not open. */
    fun dismissRefused()
}

/** Where [locator] opens; null when it names nothing, or a time of a recording, which the rows here place ([EvidenceModel.cite]). */
internal fun opens(locator: Locator): Jump? = Jump.of(locator) { null }

/**
 * The evidence open on one destination (#236 decision 11): it opens what a citation names among the files, recordings and
 * photos [found] there, plays a recording, one of its parts at a time, at a seat of its own at the app's [player], and
 * reads its transcript. Which material is open and where in it is the destination's to keep, as [kept], and this alone's to
 * change. [opener] opens the files and holds how far each came. [fetch] is MaterialFiles.open and [named] is
 * MaterialShelf.named. The work runs in [scope], off the main thread in the app.
 */
class EvidenceModel(
    private val found: StateFlow<Citable?>,
    private val kept: Kept,
    private val data: Lectures,
    private val fetch: (sha256: String, large: Boolean) -> Flow<Opened>,
    private val named: (sha256: String) -> MaterialShelf.Named,
    private val opener: MaterialsModel,
    player: Player,
    private val scope: CoroutineScope,
) : EvidenceActions {
    /** Where a destination keeps the material open. It is read and changed from any thread, and not always holding the player's lock. */
    interface Kept {
        /** Whether one may be open: on "강의" only while a lecture is. */
        val takes: Boolean

        /** The material open; null while none is. */
        val material: OpenMaterial?

        /** [material] as it changes. */
        val materials: Flow<OpenMaterial?>

        /** [event] happened to it. What it changes is changed in one step (MutableStateFlow.update): two may come at once. */
        fun on(event: LectureEvent.OfMaterial)

        /** The page pressed last does not open after all ([giveUp]). */
        fun gaveUp() = Unit
    }

    /**
     * Guards [kept] with what goes with it: the material [opener] has open is the one kept, the seat plays it, and the jobs
     * and the transcript are for it.
     */
    private val lock = player.lock

    private val refusal = MutableStateFlow<Refused?>(null)

    /** The citation [refusal] is of; null when it is of something else pressed. */
    private var refusedOf: Locator? = null

    /** Why what was pressed opened nothing. */
    val refused: StateFlow<Refused?> = refusal.asStateFlow()

    /** How far the material open came; null while none is, or the one that was is not found again yet. */
    val material: StateFlow<MaterialsModel.Session?> get() = opener.session

    /** Whether the file open is no longer among those of the shelf ([MaterialsModel.removed]). */
    val removed: StateFlow<Boolean> get() = opener.removed

    /** Whether this phone records now: nothing plays meanwhile. */
    val recording: StateFlow<Boolean> = player.recording

    private val seat: Player.Seat = player.seat(
        object : Player.Owner {
            override fun rests(ms: Long) = rested(ms)

            override fun ended() = partEnded()

            override fun lost() = opener.lost()
        },
    )

    /** How the recording open plays; null while none is. */
    val heard: StateFlow<Player.Heard?> get() = seat.heard

    private val spoken = ArtifactText(fetch, data::observePurged, scope, lock)
    private val spokenOf = MutableStateFlow<Spoken?>(null)

    /** What is known of the transcript of the audio file open; null while none is open. */
    val transcript: StateFlow<Spoken?> = spokenOf.asStateFlow()

    /** Its text, when it is of [transcript]'s version. */
    val transcriptText: StateFlow<Reading?> get() = spoken.reading

    private var naming: Job? = null
    private var counting: Job? = null

    init {
        scope.launch { opener.session.collect { hand() } }
        scope.launch { followTranscript() }
        // Only while one is told of: the rows of "강의" are read as long as someone follows them.
        scope.launch { refusal.map { it != null }.distinctUntilChanged().collectLatest { told -> if (told) found.collect { judgeAgain() } } }
    }

    override fun cite(locator: Locator) {
        val lecture = found.value
        val why = refusalOf(locator, lecture)
        if (why != null) return refuse(why, locator)
        if (locator is Locator.MediaTime) return citeTime(locator, lecture)
        when (val jump = opens(locator)) {
            is Jump.Page -> cite(jump.blob) { name -> OpenMaterial(Subject.Cited.keyOf(jump.blob), name, Place.Page(jump.page)) }
            is Jump.Slide -> citeFile(jump.blob, Place.Slide(jump.blob, jump.slide))
            is Jump.Picture -> lecture?.photos?.firstOrNull { it.blob == jump.blob }?.let(::see) ?: citeFile(jump.blob, Place.Page(0))
            else -> jump?.let { citeFile(it.blob, Place.Page(0)) }
        }
    }

    /** Why [locator] opens nothing from what is [here]; null when it opens. */
    private fun refusalOf(locator: Locator, here: Citable?): Refused? {
        val absent = if (here?.read == FeedRead.WHOLE) Refused.GONE else Refused.NOT_HERE
        if (locator is Locator.MediaTime) {
            val time = TimeIn(locator, here)
            return when {
                time.held != null || time.file?.let { OpensAs.of(it) } == OpensAs.SOUND -> null
                time.file != null -> Refused.NO_SOUND
                time.recording?.first != null -> Refused.NO_TIME
                else -> absent
            }
        }
        val jump = opens(locator)
        // A page is of the Blob itself, which needs no row here to open.
        if (jump == null || jump is Jump.Page) return null
        if (jump is Jump.Picture && here?.photos.orEmpty().any { it.blob == jump.blob }) return null
        val entry = here?.files?.firstOrNull { it.attachment.blobSha256 == jump.blob } ?: return absent
        return Refused.NOT_OPENING.takeIf { OpensAs.of(entry) == null }
    }

    /** Where the time [cited] is of what is [here]: in a recording [held] as a whole, or in one [file]. */
    private class TimeIn(cited: Locator.MediaTime, here: Citable?) {
        val recording: LectureRecording? = (cited.anchor as? MediaAnchor.Capture)?.let { anchor -> here?.recordings?.firstOrNull { it.capture == anchor.id } }
        val jump: Jump.Media? = Jump.of(cited) { recording?.recording } as? Jump.Media
        val file: MaterialShelf.Entry? = here?.files?.firstOrNull { it.attachment.blobSha256 == jump?.blob }
        val held: LectureRecording? = jump?.let { to -> here?.recordings?.firstOrNull { it.holds(to.blob) } }
    }

    private fun refuse(why: Refused, of: Locator?) = synchronized(lock) {
        refusedOf = of
        refusal.value = why
    }

    /** The rows changed: a citation they open now is refused no more, and one is gone only once the whole feed was read (D40). */
    private fun judgeAgain() = synchronized(lock) {
        val of = refusedOf.takeIf { refusal.value != null } ?: return
        refusal.value = refusalOf(of, found.value ?: return)
    }

    /** Plays from the time [cited], of a recording as a whole or of one file. */
    private fun citeTime(cited: Locator.MediaTime, lecture: Citable?) {
        val time = TimeIn(cited, lecture)
        val jump = time.jump ?: return
        when {
            time.held != null -> hear(jump.blob, jump.offsetMs, time.held)
            time.file != null -> hear(time.file, jump.offsetMs)
        }
    }

    override fun listen(recording: LectureRecording) {
        val first = recording.first
        if (first != null) hear(first, 0, recording) else refuse(Refused.NO_RECORDING, null)
    }

    override fun see(photo: LecturePhoto) {
        view(Subject.Cited(photo.blob, null, photo.type), OpenMaterial(Subject.Cited.keyOf(photo.blob), null, Place.Whole, taken = Taken(photo.at)))
    }

    /** Plays the part [blob] of [of] from [ms]: at once when it is the one open, and else once its file is here. */
    private fun hear(blob: String, ms: Long, of: LectureRecording) = sound(Subject.Cited(blob, null), materialOf(blob, ms, of))

    /** Plays the audio file [file] from [ms]. */
    private fun hear(file: MaterialShelf.Entry, ms: Long) {
        val attachment = file.attachment
        val subject = Subject.Cited(attachment.blobSha256, attachment.shownName, attachment.detectedMime)
        sound(subject, OpenMaterial(subject.key, subject.name, Place.Time(ms)))
    }

    private fun sound(subject: Subject, material: OpenMaterial) {
        synchronized(lock) {
            val session = opener.session.value
            val open = session?.step is Step.Showing && session.subject.key == subject.key && kept.material?.key == subject.key
            if (!open || seat.heard.value == null) return view(subject, material, Playing.Waiting())
            giveUp()
            refusal.value = null
            seat.playFrom((material.place as Place.Time).ms)
        }
    }

    /** Opens the part [blob] of [of] at [ms], [playing] as it is to. */
    private fun turnTo(blob: String, ms: Long, of: LectureRecording, playing: Playing) =
        view(Subject.Cited(blob, null), materialOf(blob, ms, of), playing)

    private fun materialOf(blob: String, ms: Long, of: LectureRecording) =
        OpenMaterial(Subject.Cited.keyOf(blob), null, Place.Time(ms), taken = Taken(of.at))

    override fun play() {
        synchronized(lock) {
            giveUp()
            val blob = playedBlob() ?: return
            val why = (seat.heard.value?.playing as? Playing.Paused)?.why
            val of = recordingOf(blob)
            // What follows a gap may be here by now.
            val next = if (why == Stop.GAP) of?.next(blob) else null
            when {
                why == Stop.END && of != null -> listen(of)
                of != null && next is Next.Part -> turnTo(next.blob, 0, of, Playing.Waiting())
                why == Stop.END || why == Stop.GAP -> seat.playFrom(0)
                else -> seat.play()
            }
        }
    }

    override fun pause() = seat.pause()

    override fun seek(ms: Long) {
        synchronized(lock) {
            giveUp()
            seat.seek(ms)
        }
    }

    override fun playFrom(ms: Long) {
        synchronized(lock) {
            giveUp()
            seat.playFrom(ms)
        }
    }

    override fun goTo(ms: Long) {
        synchronized(lock) {
            giveUp()
            val blob = playedBlob() ?: return
            val of = recordingOf(blob) ?: return
            val at = of.place(ms) ?: return seat.nowhere()
            if (at.blob == blob) return seek(at.offsetMs)
            val rests = seat.heard.value?.playing is Playing.Silent
            turnTo(at.blob, at.offsetMs, of, if (rests) Playing.Paused() else Playing.Waiting())
        }
    }

    /** The destination is left for another (#179 decision 4): what plays here stops, and another's sound does not. */
    fun hush() = seat.stop(Stop.AWAY)

    /** The page that waits for its file's name, when one does, does not open: the user went on to something else. */
    fun giveUp() {
        synchronized(lock) {
            if (naming?.isActive != true) return
            naming?.cancel()
            kept.gaveUp()
        }
    }

    /** What sounds as the window folds is kept where it is, though it does not rest there. */
    fun keepPlace() = synchronized(lock) { seat.heard.value?.let { rested(it.ms) } }

    private fun rested(ms: Long) {
        kept.material?.let { kept.on(LectureEvent.Rested(it.key, ms)) }
    }

    /** Holding [lock]: it goes on into the next part, or stops and says why (#179 decision 4). */
    private fun partEnded() {
        val blob = playedBlob() ?: return
        val of = recordingOf(blob)
        // Nothing follows a file; and of a recording whose rows are not here nothing tells.
        val next = of?.next(blob) ?: if (kept.material?.taken == null) Next.End else Next.Unknown
        seat.ended(next)
        if (of != null && next is Next.Part) {
            view(Subject.Cited(next.blob, null), materialOf(next.blob, 0, of), Playing.Waiting(goingOn = true), byItself = true)
        }
    }

    /** The audio file open; null while none is. */
    private fun playedBlob(): String? = playedOf(kept.material)

    private fun playedOf(open: OpenMaterial?): String? =
        open?.takeIf { it.place is Place.Time }?.let { Subject.Cited.blobOf(it.key) }

    private fun recordingOf(blob: String): LectureRecording? = found.value?.recordings?.firstOrNull { it.holds(blob) }

    /** Holding [lock]: [seat] is given the file the material open came as, or told that there is none. */
    private fun hand() {
        synchronized(lock) {
            val session = opener.session.value
            when (val step = session?.takeIf { it.purpose == Purpose.View && playedBlob() != null }?.step) {
                is Step.Showing -> seat.load(step.file, step.attempt)
                is Step.Unavailable -> seat.notHere()
                is Step.Large -> seat.questioned()
                is Step.Fetching -> Unit
                else -> seat.drop()
            }
        }
    }

    /**
     * Reads the transcript of the audio file open, as soon as there is one. One made anew does not replace the one read,
     * as with the note, until it is opened again; after a purge what is left is read.
     */
    private suspend fun followTranscript() {
        kept.materials.map { playedOf(it) }.distinctUntilChanged().collectLatest { blob ->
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

    override fun readTranscriptAgain() = spoken.again()

    override fun dismissRefused() {
        refusal.value = null
    }

    override fun view(entry: MaterialShelf.Entry) {
        view(entry, Place.Page(0))
    }

    /** Opens [entry], pressed before its destination was left: what would sound rests. */
    fun viewHushed(entry: MaterialShelf.Entry) = synchronized(lock) {
        view(entry)
        hush()
    }

    /** Opens [entry] as what it is here, a document at [place]. */
    private fun view(entry: MaterialShelf.Entry, place: Place) {
        val attachment = entry.attachment
        when (OpensAs.of(entry)) {
            OpensAs.PAGES -> view(Subject.Shelved(entry), OpenMaterial(attachment.id, attachment.shownName, place))
            OpensAs.SOUND -> hear(entry, 0)
            OpensAs.PICTURE -> itself(entry, Place.Whole)
            OpensAs.TEXT -> itself(entry, Place.Piece(0))
            null -> refuse(Refused.NOT_OPENING, null)
        }
    }

    /** Opens the original of [entry]. */
    private fun itself(entry: MaterialShelf.Entry, place: Place) {
        val attachment = entry.attachment
        val subject = Subject.Cited(attachment.blobSha256, attachment.shownName, attachment.detectedMime)
        view(subject, OpenMaterial(subject.key, subject.name, place, taken = if (entry.isSharedText) Taken(entry.createdAt) else null))
    }

    override fun export(subject: Subject) {
        synchronized(lock) {
            if (saving() || !kept.takes) return
            seat.pause()
            giveUp()
            val shown = kept.material?.takeIf { it.key == subject.key }
            kept.on(LectureEvent.MaterialOpened(shown ?: OpenMaterial(subject.key, subject.name)))
            opener.export(subject)
        }
    }

    /** A save the user gave up closes its material, as it does wherever else one is saved. */
    override fun chosen(subject: String, to: Uri?) = synchronized(lock) {
        val ours = opener.session.value?.let { it.purpose == Purpose.Export && it.subject.key == subject } == true
        if (to != null) opener.chosen(subject, to) else if (ours) close()
    }

    override fun fetchLarge() = synchronized(lock) {
        seat.agreed()
        opener.fetchLarge()
    }

    override fun retry() {
        synchronized(lock) {
            val was = seat.heard.value
            if (was?.playing == Playing.Paused(Stop.NEXT)) seat.goOn()
            // A purge took the player with the file.
            val place = kept.material?.place
            if (was == null && place is Place.Time) seat.begin(place.ms, Playing.Paused())
            opener.retry()
        }
    }

    override fun lost() = opener.lost()

    override fun showInk(shown: Boolean) = opener.showInk(shown)

    override fun fetchInk(page: Int) = opener.fetchInk(page)

    override fun inkLost(overlay: File) = opener.inkLost(overlay)

    override fun close() = synchronized(lock) {
        closing()
        kept.on(LectureEvent.MaterialClosed)
    }

    /** Lets go of the name of the material open when it [isGone], by its key: what says that it is deleted does not say its words. */
    fun forget(isGone: (key: String) -> Boolean) {
        val key = kept.material?.key?.takeIf(isGone) ?: return
        synchronized(lock) {
            kept.material?.takeIf { it.key == key }?.let { kept.on(LectureEvent.MaterialOpened(it.copy(name = null))) }
            opener.forgetName(key)
        }
    }

    override fun placed(place: Place.InPages, pages: Int) = kept.on(
        when (place) {
            is Place.Slide -> LectureEvent.SlidePlaced(place, pages)
            is Place.Page -> LectureEvent.PagePlaced(place, pages)
        },
    )

    /** A viewer on its way out for another open tells of the page it had, which is not the one to show. */
    override fun turned(attempt: Int, page: Int) {
        synchronized(lock) {
            val shown = opener.session.value?.takeIf { it.shownAs(attempt) } ?: return
            kept.on(LectureEvent.Turned(shown.subject.key, page))
            opener.turned(attempt, page)
        }
    }

    /** As in [turned], a viewer on its way out tells of a document that is open no more. */
    override fun drawingEnded(attempt: Int, page: Int?) {
        synchronized(lock) {
            val shown = opener.session.value?.takeIf { it.shownAs(attempt) } ?: return
            kept.on(LectureEvent.DrawingEnded(shown.subject.key, Drawing.End(page)))
        }
    }

    override fun drawAgain() = kept.on(LectureEvent.DrawnAgain)

    /** An original is on its way to where the user saves it, and stays until that is told. */
    fun saving(): Boolean = opener.session.value?.exporting == true

    /** Holding [lock]. */
    private fun closing() {
        giveUp()
        counting?.cancel()
        seat.drop()
        opener.close()
    }

    /** All that is open here is closed, for its destination to drop what it kept ([Kept]) itself. */
    fun drop() {
        synchronized(lock) {
            closing()
            refusal.value = null
        }
    }

    /**
     * What the rows [here] bring to the material a process before had open. Of what they are of [deleted], what is left
     * plays no more.
     */
    fun settle(here: Citable, deleted: Boolean) {
        synchronized(lock) {
            if (deleted && kept.material?.place is Place.Time && !saving()) return close()
            val material = kept.material?.takeIf { opener.session.value == null && naming?.isActive != true } ?: return
            when (val blob = Subject.Cited.blobOf(material.key)) {
                null -> here.files.firstOrNull { it.attachment.id == material.key && it.material is Material.Opens }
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
            giveUp()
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

    /** Opens the file whose Blob is [blob] as its row does. */
    private fun citeFile(blob: String, place: Place) {
        found.value?.files?.firstOrNull { it.attachment.blobSha256 == blob }?.let { view(it, place) }
    }

    /**
     * Opens [subject] as [material] has it: one a process before had open keeps all that was known of it, and a recording
     * among them rests, as [playing] is. When it opens [byItself], as nobody pressed for it, a page pressed still opens and
     * what was refused is still told of.
     */
    private fun view(subject: Subject, material: OpenMaterial, playing: Playing = Playing.Paused(), byItself: Boolean = false) {
        synchronized(lock) {
            if (saving() || !kept.takes) return
            if (!byItself) {
                giveUp()
                refusal.value = null
            }
            // Another page of the document open is cited: what ended its drawing would end it again.
            val drawing = kept.material?.drawing?.again()?.takeIf { opener.views(subject) } ?: material.drawing
            kept.on(LectureEvent.MaterialOpened(material.copy(drawing = drawing)))
            val place = material.place
            if (place is Place.Time) seat.begin(place.ms, playing) else seat.drop()
            opener.view(subject, (place as? Place.InPages)?.likely ?: 0)
            if (place is Place.Slide && place.counted == null) count(place.deck)
        }
    }

    /** Counts the slides of [deck], in no more than [COUNTS_IN_MS]: past it the deck opens at its start, as with none counted. */
    private fun count(deck: String) {
        counting?.cancel()
        counting = scope.launch {
            val slides = withTimeoutOrNull(COUNTS_IN_MS) { slidesOf(deck) }
            kept.on(LectureEvent.Counted(deck, Slides(slides)))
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
        const val COUNTS_IN_MS = 5_000L
    }
}
