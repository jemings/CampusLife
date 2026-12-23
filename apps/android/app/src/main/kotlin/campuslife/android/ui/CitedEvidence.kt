package campuslife.android.ui

import campuslife.android.data.Lectures
import campuslife.android.data.MaterialShelf
import campuslife.android.lectures.CitedRows
import campuslife.android.lectures.LectureEvent
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.after
import campuslife.android.play.Player
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Session
import campuslife.wire.Locator
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The evidence open where a list cites it (#236 decisions 8 to 12), one for the Inbox and one for "카드 복습": what
 * [EvidenceModel] opens, from the rows that hold what is cited ([Lectures.observeCited]) rather than a lecture's.
 *
 * What cites evidence is named, as a card of a review, and evidence is open only while [cites] names what cited it. Once it
 * does not, as told by [turns], what is open closes and sounds no more, and what was still looked up does not open. An
 * original being saved stays until that is told. Nothing of it is kept for the process after this one. A move to another
 * Hub ([moves]) closes all.
 */
class CitedEvidence(
    data: Lectures,
    fetch: (sha256: String, large: Boolean) -> Flow<Opened>,
    named: (sha256: String) -> MaterialShelf.Named,
    opener: MaterialsModel,
    player: Player,
    moves: StateFlow<Int>,
    private val scope: CoroutineScope,
    private val cites: () -> String? = { ALWAYS },
    turns: Flow<*> = emptyFlow<Unit>(),
) {
    /** The evidence at [locator], as [under] cites it. */
    data class Cited(val under: String, val locator: Locator)

    /**
     * What was pressed: [open], of which [material] is where it is; [before], open when that was pressed, and still what
     * plays until that has opened; [asked], still looked up; and [refused], which opened nothing.
     */
    data class State(
        val open: Cited? = null,
        val material: OpenMaterial? = null,
        val before: Cited? = null,
        val asked: Cited? = null,
        val refused: Cited? = null,
    ) {
        /** What of [session] may show with [under]: evidence only what [under] cites, and an original being saved whatever does. */
        fun shown(session: Session?, under: String?): Session? =
            session?.takeIf { it.purpose == Purpose.Export || materialUnder(under)?.key == it.subject.key }

        /** The material open, when [under] cites it. */
        fun materialUnder(under: String?): OpenMaterial? = material.takeIf { under != null && open?.under == under }

        internal val locators: Set<Locator> get() = setOfNotNull(open?.locator, before?.locator, asked?.locator, refused?.locator)
    }

    private val now = MutableStateFlow(State())

    val state: StateFlow<State> = now.asStateFlow()

    /** The rows of what was pressed; null while nothing is, and until they are first read. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val found: StateFlow<CitedRows?> = now.map { it.locators }.distinctUntilChanged()
        .flatMapLatest { if (it.isEmpty()) flowOf(null) else data.observeCited(it) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** What is open, how it plays, and why what was pressed opened nothing. */
    val evidence: EvidenceModel = EvidenceModel(
        found,
        object : EvidenceModel.Kept {
            override val takes: Boolean get() = now.value.open.let { it != null && it.under == cites() }
            override val material: OpenMaterial? get() = now.value.material
            override val materials: Flow<OpenMaterial?> = now.map { it.material }

            override fun on(event: LectureEvent.OfMaterial) = now.update {
                val left = if (event == LectureEvent.MaterialClosed) it.copy(open = null, before = null) else it
                left.copy(material = it.material.after(event))
            }
        },
        data,
        fetch,
        named,
        opener,
        player,
        scope,
    )

    /** Guards [now] with what [evidence] has open. */
    private val lock = player.lock

    private var looking: Job? = null

    init {
        val begun = moves.value
        scope.launch { moves.dropWhile { it == begun }.collect { forget() } }
        scope.launch { turns.collect { leave() } }
    }

    /** Opens the evidence at [locator] that [under] cites, once its rows are read, or tells why it does not. */
    fun cite(locator: Locator, under: String = ALWAYS) {
        val ask = Cited(under, locator)
        synchronized(lock) {
            if (under != cites() || evidence.saving()) return
            evidence.dismissRefused()
            now.update { it.copy(asked = ask, refused = null) }
            looking?.cancel()
        }
        looking = scope.launch {
            found.first { it != null && locator in it.of }
            open(ask)
        }
    }

    private fun open(ask: Cited) {
        synchronized(lock) {
            val was = now.value
            if (was.asked != ask) return
            val opens = ask.under == cites() && !evidence.saving()
            val before = if (evidence.isNaming) was.before else was.open
            // At once, as [found] is of these: without either it would have no rows to open from.
            now.update { if (opens) it.copy(open = ask, before = before, asked = null) else it.copy(asked = null) }
            if (!opens) return
            evidence.cite(ask.locator)
            if (evidence.refused.value != null) now.update { it.copy(open = was.open, refused = ask) }
        }
    }

    /** Ends what is told of evidence that did not open. */
    fun dismissRefused() = synchronized(lock) {
        evidence.dismissRefused()
        now.update { it.copy(refused = null) }
    }

    /** Closes what is open, and what is still looked up does not open. */
    fun close() = synchronized(lock) {
        now.update { it.copy(asked = null) }
        evidence.close()
    }

    /** Another destination is shown, or another app: what plays here stops, and stays open. What is still looked up does not open. */
    fun hush() = synchronized(lock) {
        now.update { it.copy(asked = null) }
        if (evidence.unname()) now.update { it.copy(open = it.before, before = null) }
        evidence.hush()
    }

    /** [cites] names something else: what the one before it cites goes. */
    private fun leave() {
        synchronized(lock) {
            val under = cites()
            val was = now.value
            if (was.refused != null && was.refused.under != under) dismissRefused()
            if (was.asked?.under != under) now.update { it.copy(asked = null) }
            if (was.open != null && was.open.under != under && !evidence.saving()) evidence.close()
        }
    }

    private fun forget() = synchronized(lock) {
        evidence.drop()
        now.value = State()
    }

    companion object {
        /** What cites evidence that may be open at any time. */
        const val ALWAYS = ""
    }
}
