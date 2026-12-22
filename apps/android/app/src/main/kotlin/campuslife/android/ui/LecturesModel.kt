package campuslife.android.ui

import android.net.Uri
import campuslife.android.data.Lectures
import campuslife.android.data.MaterialShelf
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.LectureList
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.OpenLecture
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.ArtifactBody
import campuslife.wire.Jump
import campuslife.wire.Locator
import campuslife.wire.Material
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn

/** What pressing on "강의" asks for, beside what is done with a material that is open ([MaterialActions]). */
interface LectureActions : MaterialActions {
    fun open(lecture: Lecture)

    /** Closes the material, then the session. */
    fun back()

    /** Back to the lectures, whatever is open. */
    fun leave()

    /** Shows [version] of the note, or with null the current one. */
    fun read(version: NoteVersion?)

    /** Fetches the text of the note again. */
    fun readAgain()

    /** Opens the page, the slide or the file [locator] names, and nothing for another kind ([opens]). */
    fun cite(locator: Locator)

    /** Ends what is told of a citation that did not open. */
    fun dismissRefused()
}

/** Where [locator] opens among the materials; null when it is a place in a recording or a photo, or names nothing. */
internal fun opens(locator: Locator): Jump? = Jump.of(locator) { null }

/**
 * "강의" (#179): the lectures as [data] has them, and what is open, which [OpenLecture] is and this alone changes. The text
 * of the note is read when it is first shown and kept while its session is open, so neither a fold, another tab, a copy
 * pruned nor the cache read again takes it from the reader. [fetch] is MaterialFiles.open; [materials] makes the model
 * that opens this session's files, given the shelf to find them on, and holds how far each came; which one is open and
 * where in it is [open]'s. [named] is MaterialShelf.named. The work runs in [scope], off the main thread in the app.
 */
class LecturesModel(
    private val data: Lectures,
    private val fetch: (sha256: String, large: Boolean) -> Flow<Opened>,
    private val named: (sha256: String) -> MaterialShelf.Named,
    materials: (Flow<List<MaterialShelf.Entry>>) -> MaterialsModel,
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
    }

    /** A citation whose file does not open, and what it is here ([material]); null when it is not among the session's. */
    data class Refused(val material: Material?)

    private val now = MutableStateFlow<OpenLecture?>(null)

    val open: StateFlow<OpenLecture?> = now.asStateFlow()

    val list: StateFlow<LectureList?> = data.observeList().stateIn<LectureList?>(scope, SharingStarted.WhileSubscribed(0), null)

    val detail: StateFlow<LectureDetail?> = MutableStateFlow(null)

    val note: StateFlow<Reading?> = MutableStateFlow(null)

    val refused: StateFlow<Refused?> = MutableStateFlow(null)

    private val opener: MaterialsModel = materials(flowOf(emptyList()))

    val material: StateFlow<MaterialsModel.Session?> get() = opener.session

    fun restore(saved: OpenLecture?) = Unit

    override fun open(lecture: Lecture) = Unit

    override fun back() = Unit

    override fun leave() = Unit

    override fun read(version: NoteVersion?) = Unit

    override fun readAgain() = Unit

    override fun cite(locator: Locator) = Unit

    override fun dismissRefused() = Unit

    override fun view(entry: MaterialShelf.Entry) = Unit

    override fun export(subject: Subject) = Unit

    override fun chosen(subject: String, to: Uri?) = Unit

    override fun fetchLarge() = Unit

    override fun retry() = Unit

    override fun lost() = Unit

    override fun close() = Unit

    override fun turned(page: Int) = Unit
}
