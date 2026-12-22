package campuslife.android.ui

import android.util.Log
import campuslife.android.lectures.NoteVersion
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.LecturesModel.Reading
import campuslife.android.ui.LecturesModel.Text
import campuslife.wire.ArtifactBody
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * The text of the one Artifact read, a lecture's note or a recording's transcript (#179): fetched through [fetch], which is
 * MaterialFiles.open, and kept until another is read, so no copy pruned nor row that comes takes it from the reader. A
 * purge does ([purged], Lectures.observePurged), whatever screen shows. [lock] is its owner's, and [shown] is called
 * holding it, as the text of a version came.
 */
internal class ArtifactText(
    private val fetch: (sha256: String, large: Boolean) -> Flow<Opened>,
    private val purged: (NoteVersion) -> Flow<Boolean>,
    private val scope: CoroutineScope,
    private val lock: Any,
    private val shown: (NoteVersion) -> Unit = {},
) {
    private val now = MutableStateFlow<Reading?>(null)

    /** Null while none is read. */
    val reading: StateFlow<Reading?> = now.asStateFlow()
    private var fetching: Job? = null

    init {
        scope.launch { readPurged().collect { (version, purged) -> judge(version, purged) } }
    }

    /** The version read and whether the Hub purged it: followed only while there is one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun readPurged(): Flow<Pair<NoteVersion, Boolean>> =
        now.map { it?.version }.distinctUntilChanged()
            .flatMapLatest { version -> if (version == null) emptyFlow() else purged(version).map { version to it } }

    /** Drops the text of [version] once it is [purged]; and reads it again if the Hub has it after all, as restored. */
    private fun judge(version: NoteVersion, purged: Boolean) {
        synchronized(lock) {
            val read = now.value?.takeIf { it.version == version } ?: return
            if (purged) {
                fetching?.cancel()
                now.value = Reading(version, Text.Purged)
            } else if (read.step == Text.Purged) {
                load(version)
            }
        }
    }

    /** Reads [version], unless it is the one read already or that did not come. */
    fun bring(version: NoteVersion) {
        synchronized(lock) { if (now.value?.version != version) load(version) }
    }

    /** Fetches the text again. */
    fun again() {
        synchronized(lock) { now.value?.let { load(it.version) } }
    }

    /** Nothing is read any more. */
    fun drop() {
        synchronized(lock) {
            fetching?.cancel()
            now.value = null
        }
    }

    /** Holding [lock]. A copy gone before it was read is fetched again once, as MaterialFiles' Ready says. */
    private fun load(version: NoteVersion) {
        fetching?.cancel()
        now.value = Reading(version, Text.Coming(null))
        fetching = scope.launch(start = CoroutineStart.LAZY) {
            val job = coroutineContext.job
            repeat(2) { again ->
                var gone = false
                fetch(version.body, false).collect { opened ->
                    val text = when (opened) {
                        is Opened.Progress -> Text.Coming(opened)
                        is Opened.Unavailable -> Text.Unavailable(opened.reason)
                        // No body the app reads is near the size that is asked about: ArtifactBody would not read it.
                        is Opened.Large -> Text.Unreadable
                        is Opened.Ready -> bodyOf(opened.file)
                    }
                    gone = text == null
                    if (text != null) show(job, version, text)
                }
                if (!gone) return@launch
                if (again == 1) show(job, version, Text.Unavailable(Reason.CLEARED))
            }
        }.also { it.start() }
    }

    /** Shows [text] while [job] is the one that reads: one that comes after another was read, or none, is dropped. */
    private fun show(job: Job, version: NoteVersion, text: Text) {
        synchronized(lock) {
            if (!job.isActive) return
            now.value = Reading(version, text)
            if (text is Text.Shown) shown(version)
        }
    }

    companion object {
        private const val TAG = "ArtifactText"

        /** The Artifact body [file] holds; null when the file went before it was read. */
        fun bodyOf(file: File): Text? = try {
            Text.Shown(file.inputStream().use(ArtifactBody::read))
        } catch (gone: IOException) {
            null
        } catch (unreadable: IllegalArgumentException) {
            // Not the exception itself: what it says may quote the body.
            Log.w(TAG, "an Artifact body cannot be read: ${unreadable.javaClass.simpleName}")
            Text.Unreadable
        }
    }
}
