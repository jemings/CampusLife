package campuslife.android.ui

import android.os.Bundle
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialFiles.Opened
import campuslife.android.data.MaterialShelf
import campuslife.android.lectures.LectureEvent
import campuslife.android.lectures.OpenMaterial
import campuslife.android.lectures.Stock
import campuslife.android.lectures.after
import campuslife.android.play.Player
import campuslife.android.ui.MaterialsModel.Subject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/**
 * "자료" on the capture tab (#311): the [things] taken in, and the one that is open, as on "강의" but of no lecture. What is open
 * is kept for the process after this one ([saved]). [data], [fetch], [named], [opener] and [player] are [EvidenceModel]'s. The
 * work runs in [scope], off the main thread in the app.
 */
class StockModel(
    things: Flow<Stock>,
    data: Lectures,
    fetch: (sha256: String, large: Boolean) -> Flow<Opened>,
    named: (sha256: String) -> MaterialShelf.Named,
    opener: MaterialsModel,
    player: Player,
    scope: CoroutineScope,
) {
    private val now = MutableStateFlow<OpenMaterial?>(null)

    /** What is open, and where in it; null while none is. */
    val open: StateFlow<OpenMaterial?> = now.asStateFlow()

    /** Guards [now] with what [evidence] has open. */
    private val lock = player.lock

    /** Null until it is first read. Followed only while a screen shows it. */
    val stock: StateFlow<Stock?> = things.onEach(::settle).stateIn<Stock?>(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    val evidence: EvidenceModel = EvidenceModel(
        stock,
        object : EvidenceModel.Kept {
            override val takes: Boolean get() = true
            override val material: OpenMaterial? get() = now.value
            override val materials: Flow<OpenMaterial?> = now

            override fun on(event: LectureEvent.OfMaterial) = now.update { it.after(event) }
        },
        data,
        fetch,
        named,
        opener,
        player,
        scope,
    )

    fun saved(): Bundle? = synchronized(lock) {
        evidence.keepPlace()
        now.value?.toBundle()
    }

    /** What a process before this one left open ([saved]); it opens again as the screen reads the rows. */
    fun restore(saved: Bundle) {
        now.value = materialOf(saved)
    }

    /** What was left open opens again, and is let go when its row is there no more. */
    private fun settle(here: Stock) = synchronized(lock) {
        evidence.settle(here, deleted = false)
        now.update { open -> open?.takeIf { evidence.material.value != null || Subject.Cited.blobOf(it.key) != null } }
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L
    }
}
