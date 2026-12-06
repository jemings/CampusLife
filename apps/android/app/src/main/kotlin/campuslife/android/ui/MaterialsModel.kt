package campuslife.android.ui

import android.net.Uri
import android.util.Log
import campuslife.android.data.MaterialShelf
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.wire.Material
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** What pressing on "Hub의 자료" asks for. */
interface MaterialActions {
    /** Opens what [entry] opens, in the viewer. */
    fun view(entry: MaterialShelf.Entry)

    /** Saves [entry]'s original where the user chose, [to]. */
    fun save(entry: MaterialShelf.Entry, to: Uri)

    /** The user's yes to a large Blob over a metered network. */
    fun fetchLarge()

    /** Does again what the session did, from the start. */
    fun retry()

    fun close()

    /** The viewer found the file it was given gone. */
    fun lost()
}

/**
 * "Hub의 자료" in the capture tab (#76 PR2): the [shelf], and the one open the user started, as a [Session]. [open] is
 * MaterialFiles.open; [save] writes a file where the user chose and throws an IOException when it cannot. The work
 * runs in [scope], off the main thread in the app.
 */
class MaterialsModel(
    shelf: Flow<List<MaterialShelf.Entry>>,
    private val open: (sha256: String, large: Boolean) -> Flow<Opened>,
    private val save: (from: File, to: Uri) -> Unit,
    private val scope: CoroutineScope,
) : MaterialActions {
    /** What an open is for. */
    sealed interface Purpose {
        data object View : Purpose

        data class Save(val to: Uri) : Purpose
    }

    /** Where an open stands, as the screen shows it. */
    sealed interface Step {
        /** The Blob is coming; [progress] is null until its size is known. */
        data class Fetching(val progress: Opened.Progress?) : Step

        data class Showing(val file: File) : Step

        data class Unavailable(val reason: Reason) : Step

        /** Over a metered network, [bytes] were still to come: nothing comes until the user says yes. */
        data class Large(val bytes: Long) : Step

        data object Saved : Step

        data object NotSaved : Step
    }

    data class Session(val entry: MaterialShelf.Entry, val purpose: Purpose, val step: Step)

    /** The shelf, followed only while a screen shows it. */
    val entries: StateFlow<List<MaterialShelf.Entry>> = shelf.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptyList())

    private val current = MutableStateFlow<Session?>(null)

    /** The open the user started, null while the list shows. */
    val session: StateFlow<Session?> = current.asStateFlow()

    /** Guards [running] and the session it sets, so a step that comes as the user closes is not shown after. */
    private val lock = Any()

    private var running: Job? = null

    /** Whether the session already fetched again a copy found gone: a second loss is told, not fetched again. */
    @Volatile
    private var refetched = false

    override fun view(entry: MaterialShelf.Entry) {
        if (entry.material !is Material.Opens) return
        begin(Session(entry, Purpose.View, Step.Fetching(null)))
    }

    override fun save(entry: MaterialShelf.Entry, to: Uri) = begin(Session(entry, Purpose.Save(to), Step.Fetching(null)))

    override fun fetchLarge() {
        val now = current.value ?: return
        if (now.step is Step.Large) run(now, large = true)
    }

    override fun retry() {
        val now = current.value ?: return
        begin(now)
    }

    override fun close() = synchronized(lock) {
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
            run(now, large = false)
        }
    }

    private fun begin(session: Session) {
        refetched = false
        run(session, large = false)
    }

    /**
     * Opens the Blob [session] is for: what opens for viewing, the original for a save. The one rule for a copy that
     * goes before it is read, by the viewer or the save: it is fetched again once, then the loss is told.
     */
    private fun run(session: Session, large: Boolean) = synchronized(lock) {
        running?.cancel()
        val blob = when (session.purpose) {
            Purpose.View -> (session.entry.material as Material.Opens).blob
            is Purpose.Save -> session.entry.attachment.blobSha256
        }
        current.value = session.copy(step = Step.Fetching(null))
        running = scope.launch {
            val job = coroutineContext.job
            var again = true
            while (again) {
                again = false
                open(blob, large).collect { opened ->
                    val step = stepOf(session, opened)
                    if (step == null) {
                        again = true
                    } else {
                        synchronized(lock) { if (job.isActive) current.value = session.copy(step = step) }
                    }
                }
            }
        }
    }

    /** The step [opened] makes of [session]; null when a save's copy went and the open runs again, once. */
    private fun stepOf(session: Session, opened: Opened): Step? = when (opened) {
        is Opened.Progress -> Step.Fetching(opened)
        is Opened.Unavailable -> Step.Unavailable(opened.reason)
        is Opened.Large -> Step.Large(opened.bytes)
        is Opened.Ready -> when (val purpose = session.purpose) {
            Purpose.View -> Step.Showing(opened.file)
            is Purpose.Save -> saved(session, opened.file, purpose.to)
        }
    }

    private fun saved(session: Session, file: File, to: Uri): Step? = try {
        save(file, to)
        Step.Saved
    } catch (failed: IOException) {
        if (!file.exists() && !refetched) {
            refetched = true
            null
        } else {
            Log.w(TAG, "a material was not saved", failed)
            if (file.exists()) Step.NotSaved else Step.Unavailable(Reason.CLEARED)
        }
    }

    private companion object {
        const val TAG = "MaterialsModel"
        const val STOP_AFTER_MS = 5_000L
    }
}
