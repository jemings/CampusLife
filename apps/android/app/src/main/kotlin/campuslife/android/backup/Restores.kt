package campuslife.android.backup

import campuslife.android.data.Origin
import campuslife.android.data.OwnerDevice
import campuslife.android.data.Staging
import campuslife.android.data.StoreFolder
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitReading
import campuslife.android.github.Paced
import campuslife.android.github.Repositories
import campuslife.android.github.Repositories.Standing
import campuslife.android.github.Unfit
import campuslife.android.github.chosen
import campuslife.android.github.tokens
import campuslife.owner.canBeChanged
import campuslife.owner.readBackup
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** What keeps another database from taking the place of the one in use. */
enum class Busy { RECORDING, WRITING }

/** The repository cannot be read, for the reason [why]. */
class Unreadable(val why: Unfit) : Exception("the repository cannot be read: $why")

/**
 * Takes the rows of a backup back to the phone (D60). Whatever ends it before the end leaves the phone as it was, and the next one begins
 * from the start. At the end the process ends by [beginAnew], and the next one opens the other database: so nothing in the process is left
 * that holds a row of before.
 */
class Restores(
    private val connection: GitHubConnection,
    private val backups: Backups,
    private val owner: OwnerDevice,
    private val store: StoreFolder,
    private val staging: Staging,
    /** What is being written now that the end of the process would cut off. */
    val busy: () -> Busy?,
    private val beginAnew: () -> Unit,
    private val elapsed: () -> Long,
    private val sleep: (ms: Long) -> Unit = Thread::sleep,
) {
    /** Whether there is a repository to ask for. */
    fun isConnected(): Boolean = connection.now().let { it.tokens != null && it.chosen != null }

    /** What the repository holds: its [newest] backup, null where there is no commit, and that it is [open] to others, if it is. */
    class Look(val repository: String, val open: Unfit?, val newest: Stored?)

    /** Asks GitHub what there is. Throws [GitHubTrouble] or [Unreadable]. */
    suspend fun look(): Look = reading { place, reading -> Look(place.name, place.open, reading.newest()) }

    /** The [page], from 1, of the backups before [newest]. */
    suspend fun earlier(page: Int, newest: Stored?): BackupReading.Page = reading { _, reading -> reading.earlier(page, newest) }

    /** What the files of a backup are, before they are fetched. */
    suspend fun contentsOf(stored: Stored): BackupReading.Contents = reading { _, reading -> reading.contentsOf(stored.commit) }

    sealed interface Step {
        /** A backup is being made, which ends first. */
        data object Queued : Step

        data class Fetching(val progress: BackupReading.Progress) : Step

        /** [done] of [all] rows are checked and written. */
        data class Writing(val done: Int, val all: Long) : Step

        /** Something else is, which ends first. */
        data class Waiting(val busy: Busy) : Step
    }

    /**
     * Has the backup [stored] of [contents] take the place of the rows there are. Once it is whole beside them, [ready] is told how many of
     * its items a newer app made that this one cannot change, and the database changes as that returns. No backup is made meanwhile: it
     * would be one of rows that are on their way out, over the one that is restored.
     *
     * Throws [GitHubTrouble], [Unreadable], [NoRoom], [campuslife.owner.Refused], and whatever a phone without room throws.
     */
    suspend fun restore(stored: Stored, contents: BackupReading.Contents, tell: (Step) -> Unit, ready: suspend (newer: Int) -> Unit) {
        tell(Step.Queued)
        backups.alone {
            val (repository, made, newer) = reading { place, reading ->
                val files = reading.fetch(contents) { tell(Step.Fetching(it)) }
                val rows = (files.size - 1).toLong()
                var done = 0
                var newer = 0
                val made = staging.make { take ->
                    readBackup(files) { row ->
                        ensureActive()
                        if (!canBeChanged(row)) newer++
                        take(row)
                        tell(Step.Writing(++done, rows))
                    }
                }
                Triple(place.repository, made, newer)
            }
            try {
                ready(newer)
                handOver(tell) { held -> store.replaceWith(made.folder, Origin(repository, stored.commit, made.epoch), held); true }
            } finally {
                // Nothing where it took its place.
                made.folder.deleteRecursively()
            }
        }
    }

    /** What others took the place of, the latest first. */
    suspend fun replaced(): List<StoreFolder.Replaced> = withContext(Dispatchers.IO) { store.replaced() }

    /** How many records the phone has. */
    suspend fun records(): Int = withContext(Dispatchers.IO) { owner.records() }

    /** Has what was replaced [at] take the place of the rows there are, which go aside in the same way. False when it is not whole. */
    suspend fun bringBack(at: Instant, tell: (Step) -> Unit): Boolean = backups.alone { handOver(tell) { held -> store.bringBack(at, held) } }

    private suspend fun handOver(tell: (Step) -> Unit, give: (StoreFolder.Held) -> Boolean): Boolean {
        while (true) {
            val now = busy()
            if (now != null) tell(Step.Waiting(now)) else withContext(Dispatchers.IO) { handOver(give) }?.let { return it }
            delay(AGAIN_MS)
        }
    }

    /** Null where something began just before nothing could any more. */
    private fun handOver(give: (StoreFolder.Held) -> Boolean): Boolean? = owner.handOver { held ->
        if (busy() != null) null else give(held).also { isNext -> if (isNext) beginAnew() }
    }

    private class Place(val repository: Long, val name: String, val branch: String, val open: Unfit?)

    private suspend fun <T> reading(work: suspend CoroutineScope.(Place, BackupReading) -> T): T = withContext(Dispatchers.IO) {
        val approval = Paced(connection.held(), elapsed, sleep) { ensureActive() }
        val place = placeOf(Repositories(approval).standing())
        BackupReading(GitReading(approval, place.repository, place.branch), staging.files, staging::room, sleep) { ensureActive() }.use { work(place, it) }
    }

    /** One that others can read, or that nobody may write to, can be read all the same. */
    private fun placeOf(standing: Standing): Place {
        val id = standing.chosen.repository.id
        return when (standing) {
            is Standing.Fit -> Place(id, standing.chosen.repository.name, standing.branch, null)
            is Standing.Refused -> when (standing.why) {
                Unfit.GONE, Unfit.DISABLED, Unfit.TRANSFERRED -> throw Unreadable(standing.why)
                Unfit.PUBLIC, Unfit.INTERNAL, Unfit.ARCHIVED, Unfit.READ_ONLY, Unfit.UNSAID -> {
                    val found = standing.found
                    Place(id, found?.name ?: standing.chosen.repository.name, found?.branch ?: throw GitHubTrouble.Strange("a repository without a default branch"), standing.why)
                }
            }
        }
    }

    private companion object {
        const val AGAIN_MS = 200L
    }
}
