package campuslife.android.ui

import android.util.Log
import campuslife.android.backup.BackupReading
import campuslife.android.backup.Busy
import campuslife.android.backup.NoRoom
import campuslife.android.backup.Restores
import campuslife.android.backup.Stored
import campuslife.android.backup.Unreadable
import campuslife.android.data.StoreFolder
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Unfit
import campuslife.owner.Refusal
import campuslife.owner.Refused
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What "데이터 복원" shows. */
data class RestoreState(
    val there: There = There.Asked,
    /** The backups before the newest, once the user asked for them. */
    val earlier: Earlier? = null,
    /** What others took the place of, the latest first. */
    val replaced: List<StoreFolder.Replaced> = emptyList(),
    val question: Question? = null,
    val doing: Doing? = null,
    /** What the last press came to. */
    val said: Said? = null,
) {
    /** What the repository holds. */
    sealed interface There {
        data object Asked : There

        /** There is no repository to read, which is chosen on "데이터 백업". */
        data object Unconnected : There

        data class Found(val look: Restores.Look) : There

        data class Failed(val why: Said) : There
    }

    data class Earlier(val backups: List<Stored>, val pages: Int, val more: Boolean, val asks: Boolean = false, val why: Said? = null)

    /** The user is asked before anything changes. */
    sealed interface Question {
        /** [records] are on the phone, and would be replaced; [others] bytes of the repository come along, null where that is not told. */
        data class Replace(val backup: Stored.Said, val records: Int, val others: Long?) : Question {
            val isLarge: Boolean get() = others == null || others > LARGE
        }

        /** So many [items] of the backup cannot be changed by this app. */
        data class Newer(val items: Int) : Question

        data class BringBack(val to: StoreFolder.Replaced, val records: Int) : Question
    }

    sealed interface Doing {
        data object Preparing : Doing

        data class Under(val step: Restores.Step) : Doing

        /** All is there, and the app begins anew as soon as the user has it in front. */
        data object Ready : Doing

        data object Ending : Doing
    }

    sealed interface Said {
        data class Trouble(val why: GitHubTrouble) : Said

        data class Closed(val why: Unfit) : Said

        data class NotRestored(val why: Refusal) : Said

        data object NoRoom : Said

        /** The phone took something not, as where it has no room left. */
        data object NotStored : Said

        data object Recording : Said

        /** Another backup came since the one the user pressed. */
        data object NewerThere : Said

        data object GivenUp : Said

        data object NotWhole : Said

        /** The rows are those of a backup now, or those of before it again. */
        data class Begun(val isRestored: Boolean, val records: Int) : Said
    }

    companion object {
        const val LARGE = 50_000_000L
    }
}

/**
 * "데이터 복원" (D60): which backup, one question where the phone has rows, and the way to the next process. GitHub is asked only for a
 * press, or as the screen comes to the front. The work runs in [scope], off the main thread in the app.
 */
class RestoreModel(private val restores: Restores, private val scope: CoroutineScope) {
    private val current = MutableStateFlow(RestoreState())
    val state: StateFlow<RestoreState> = current.asStateFlow()

    private val came = MutableStateFlow(false)

    /** The app is to open this screen, until [shown]. */
    val arrived: StateFlow<Boolean> = came.asStateFlow()

    private val front = MutableStateFlow(false)
    private var looking: Job? = null
    private var work: Job? = null

    /** What the user answers the question with. */
    private var answer: CompletableDeferred<Boolean>? = null

    /** "데이터 복원" is to be seen, whatever is open. */
    fun open() {
        came.value = true
    }

    fun shown() {
        came.value = false
    }

    /** Another database took the place of the one before as this process began. */
    suspend fun begun(isRestored: Boolean) {
        val records = restores.records()
        current.update { it.copy(said = RestoreState.Said.Begun(isRestored, records)) }
    }

    /** The screen is in front now, or no longer: the app begins anew only under the user's eyes. */
    fun front(isIt: Boolean) {
        front.value = isIt
        if (isIt && current.value.doing == null) look()
    }

    /** "다시 확인", and the screen coming to the front. */
    fun look() {
        if (looking?.isActive == true) return
        looking = scope.launch {
            val replaced = restores.replaced()
            current.update { it.copy(replaced = replaced, there = if (it.there is RestoreState.There.Found) it.there else RestoreState.There.Asked) }
            val there = when {
                !restores.isConnected() -> RestoreState.There.Unconnected
                else -> asked { RestoreState.There.Found(restores.look()) } ?: return@launch
            }
            show(there)
        }
    }

    private fun show(there: RestoreState.There) = current.update {
        val isSame = (it.there as? RestoreState.There.Found)?.look?.newest == (there as? RestoreState.There.Found)?.look?.newest
        it.copy(there = there, earlier = it.earlier.takeIf { isSame })
    }

    /** What [ask] finds, or why it finds nothing; null is that nobody waits for it any more. */
    private suspend fun asked(ask: suspend () -> RestoreState.There): RestoreState.There? = try {
        ask()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        RestoreState.There.Failed(saidOf(failure))
    }

    /** "이전 백업", and more of them. */
    fun earlier() {
        val before = current.value.earlier
        if (before?.asks == true) return
        val newest = (current.value.there as? RestoreState.There.Found)?.look?.newest
        current.update { it.copy(earlier = (before ?: RestoreState.Earlier(emptyList(), 0, more = false)).copy(asks = true, why = null)) }
        scope.launch {
            val next = try {
                val page = restores.earlier((before?.pages ?: 0) + 1, newest)
                RestoreState.Earlier(before?.backups.orEmpty() + page.backups, (before?.pages ?: 0) + 1, page.more)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                RestoreState.Earlier(before?.backups.orEmpty(), before?.pages ?: 0, more = true, why = saidOf(failure))
            }
            current.update { it.copy(earlier = next) }
        }
    }

    /** "복원" of [stored], with one question before it where the phone has rows or much comes along. */
    fun restore(stored: Stored) {
        val backup = stored.said ?: return
        begin {
            if (restores.busy() == Busy.RECORDING) return@begin RestoreState.Said.Recording
            if (stored == (current.value.there as? RestoreState.There.Found)?.look?.newest) {
                val now = restores.look()
                show(RestoreState.There.Found(now))
                if (now.newest != stored) return@begin RestoreState.Said.NewerThere
            }
            val contents = restores.contentsOf(stored)
            val question = RestoreState.Question.Replace(backup, restores.records(), contents.others)
            if ((question.records > 0 || question.isLarge) && !answerTo(question)) return@begin null
            restore(stored, contents)
            null
        }
    }

    private suspend fun restore(stored: Stored, contents: BackupReading.Contents) = restores.restore(stored, contents, ::tell) { newer ->
        if (newer > 0 && !answerTo(RestoreState.Question.Newer(newer))) throw GivenUp()
        current.update { it.copy(doing = RestoreState.Doing.Ready) }
        front.first { it }
    }

    /** "복원 전 기록으로 되돌리기", to what was there until [to]. */
    fun bringBack(to: StoreFolder.Replaced) = begin {
        if (restores.busy() == Busy.RECORDING) return@begin RestoreState.Said.Recording
        if (!answerTo(RestoreState.Question.BringBack(to, restores.records()))) return@begin null
        if (restores.bringBack(to.at, ::tell)) null else RestoreState.Said.NotWhole
    }

    private fun tell(step: Restores.Step) = current.update { if (it.doing is RestoreState.Doing.Ending) it else it.copy(doing = RestoreState.Doing.Under(step)) }

    /** The user took back what was asked for. */
    private class GivenUp : CancellationException("given up")

    /** Does one thing at a time, which says what it came to. Once the app is to begin anew there is no end of it here. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun begin(step: suspend () -> RestoreState.Said?) {
        // What the screen says is under way is, and nothing else: the job of the step before may take a moment longer to end.
        if (current.getAndUpdate { if (it.doing == null) it.copy(doing = RestoreState.Doing.Preparing, said = null) else it }.doing != null) return
        // Given up before it began, it says so all the same.
        work = scope.launch(start = CoroutineStart.ATOMIC) {
            val said = try {
                step()
            } catch (_: CancellationException) {
                RestoreState.Said.GivenUp
            } catch (failure: Exception) {
                saidOf(failure)
            }
            current.update { it.copy(doing = null, question = null, said = said) }
        }
    }

    private suspend fun answerTo(question: RestoreState.Question): Boolean {
        val answered = CompletableDeferred<Boolean>().also { answer = it }
        current.update { it.copy(question = question) }
        return answered.await()
    }

    fun confirm() = reply(true)

    fun refuse() = reply(false)

    private fun reply(isYes: Boolean) {
        current.update { it.copy(question = null) }
        answer?.complete(isYes)
    }

    /** "그만두기": what is on its way from GitHub is waited for, and nothing is done with it. */
    fun giveUp() {
        if (current.getAndUpdate { if (it.doing == null) it else it.copy(doing = RestoreState.Doing.Ending) }.doing == null) return
        work?.cancel()
    }

    private fun saidOf(failure: Exception): RestoreState.Said = when (failure) {
        is GitHubTrouble -> RestoreState.Said.Trouble(failure)
        is Unreadable -> RestoreState.Said.Closed(failure.why)
        is Refused -> RestoreState.Said.NotRestored(failure.why)
        is NoRoom -> RestoreState.Said.NoRoom
        else -> {
            // Its message may hold what a row says.
            Log.w(TAG, "a restore ended: ${failure.javaClass.simpleName} at ${failure.stackTrace.firstOrNull()}")
            RestoreState.Said.NotStored
        }
    }

    private companion object {
        const val TAG = "RestoreModel"
    }
}
