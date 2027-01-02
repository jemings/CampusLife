package campuslife.android.ui

import campuslife.android.backup.Backup
import campuslife.android.backup.BackupWaking
import campuslife.android.backup.Backups
import campuslife.android.backup.Halt
import campuslife.android.backup.LastBackup
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * How the backup of the rows to the chosen repository stands (#312): the [last] one, and how many rows are other since, [waits].
 * Without a last one, [holdsNone] is that a try found none in the repository; until then it is not known.
 */
data class Copies(val last: Backup?, val waits: Int, val doing: Doing, val isLate: Boolean = false, val holdsNone: Boolean = false) {
    sealed interface Doing {
        /** Nothing is under way, and nothing was in the way. */
        data object Nothing : Doing

        /** The user pressed, and it was not tried since: it begins once there is a network. */
        data object Awaited : Doing

        /** [sent] of [all] files are at GitHub; of 0 while it is looked what has to go. */
        data class Under(val sent: Int, val all: Int) : Doing

        /** The last try made none. */
        data class Halted(val why: Halt) : Doing
    }

    /** That the last try found the repository unfit, which GitHub may say otherwise of by now. */
    val foundUnfit: Halt.Unfit? get() = (doing as? Doing.Halted)?.why as? Halt.Unfit
}

/** The backups as a screen sees them and presses for them. */
interface Copying {
    /** Null while there is no chosen repository. */
    val copies: Flow<Copies?>

    /** What is known of the last backup, also without a repository; null while that is read. */
    val last: Flow<LastBackup?>

    /** Makes a backup at once. Waits for the disk. */
    fun backUp()

    /** Has this phone go on from [commit], which the user was asked about, and makes a backup at once. */
    fun goOnFrom(commit: String)
}

class BackupCopying(private val backups: Backups, private val waking: BackupWaking) : Copying {
    override val copies: Flow<Copies?> = combine(backups.observe(), waking.isAwaited) { now, awaited ->
        val doing = when {
            now == null -> return@combine null
            now.under != null -> Copies.Doing.Under(now.under.sent, now.under.all)
            awaited -> Copies.Doing.Awaited
            else -> now.notes.halt?.let(Copies.Doing::Halted) ?: Copies.Doing.Nothing
        }
        Copies(now.notes.last, now.waits, doing, now.notes.late, now.notes.holdsNone)
    }
    override val last: Flow<LastBackup?> = backups.observeLast()

    override fun backUp() = waking.press()

    override fun goOnFrom(commit: String) {
        backups.goOnFrom(commit)
        waking.press()
    }
}
