package campuslife.android.backup

import campuslife.android.github.Approval
import campuslife.android.github.GitDatabase
import campuslife.android.github.GitDatabase.Put
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Repositories
import campuslife.owner.BackupFiles
import campuslife.owner.BackupShape
import campuslife.owner.Bundles
import campuslife.owner.GitEntry
import campuslife.owner.Head
import campuslife.owner.Moment
import campuslife.owner.Next
import campuslife.owner.Said
import campuslife.owner.Unsound
import campuslife.owner.changes
import campuslife.owner.instantText
import campuslife.owner.nextBackup
import campuslife.owner.withManifest
import java.time.Instant

/** A backup that is whole: [commit] holds the [rows] rows there were at [at], when the owner's change_seq was [changeSeq]. */
data class Backup(val commit: String, val at: String, val changeSeq: Long, val rows: Int)

/** How far a backup came that no branch leads to yet: a [tree] on the way from the commit [parent] to the next. */
data class Partial(val parent: String, val tree: String)

/**
 * One backup of the rows, from looking at the repository to moving its branch (packages/api-contracts/backup/README.md, "쓰기"). It
 * may die after any request: until the branch moves the last backup is the one there, and after that the next try finds nothing to do.
 */
class BackupRun(
    private val approval: Approval,
    private val moment: () -> Moment,
    private val now: () -> Instant,
    private val deviceName: String,
    /** The commit the user chose to go on from. */
    private val over: String?,
    private val partial: () -> Partial?,
    /** Keeps how far this came, for the next try. */
    private val keep: (Partial?) -> Unit,
    /** Says how many files of how many are sent. */
    private val tell: (Int, Int) -> Unit,
) {
    sealed interface End {
        data class Made(val backup: Backup) : End

        data class Halted(val why: Halt) : End
    }

    private sealed interface Round {
        class Ended(val end: End) : Round

        /** The repository is not as it was looked at. */
        data object Moved : Round

        /** GitHub made something else of what was sent. */
        data object MadeOtherwise : Round
    }

    /** Throws [GitHubTrouble] when GitHub cannot be asked. */
    fun run(): End {
        var otherwise = 0
        repeat(ROUNDS) {
            when (val round = round(deletionsFirst = otherwise > 0)) {
                is Round.Ended -> return round.end
                Round.Moved -> Unit
                Round.MadeOtherwise -> if (++otherwise == 2) return End.Halted(Halt.Stopped.MADE_OTHERWISE)
            }
        }
        return End.Halted(Halt.Passing.BUSY)
    }

    private fun round(deletionsFirst: Boolean): Round {
        val place = when (val standing = Repositories(approval).standing()) {
            is Repositories.Standing.Refused -> return halted(Halt.Unfit(standing.why))
            is Repositories.Standing.Fit -> Place(standing)
        }
        return place.round(deletionsFirst)
    }

    private fun halted(why: Halt) = Round.Ended(End.Halted(why))

    /** The repository and the branch that are written to. */
    private inner class Place(private val standing: Repositories.Standing.Fit) {
        private val repository = standing.chosen.repository
        private val git = GitDatabase(approval, repository.id)

        /** Null while this is still the place and may be written to, and otherwise what comes of it. **Ask before every write** (D56). */
        private fun isLeft(): Round? = when (val now = Repositories(approval).standing()) {
            is Repositories.Standing.Refused -> halted(Halt.Unfit(now.why))
            is Repositories.Standing.Fit -> Round.Moved.takeIf { now.chosen.repository.id != repository.id || now.branch != standing.branch }
        }

        fun round(deletionsFirst: Boolean): Round {
            val commit = git.head(standing.branch) ?: return begun()
            val base = git.treeOf(commit)
            val root = git.folder(base).entries
            if (root[BackupShape.FOLDER]?.isFolder == false) return halted(Halt.Stopped.IN_THE_WAY)
            val top = own(root)
            val manifest = top.entries[BackupShape.MANIFEST_NAME]?.takeIf { !it.isFolder }
                ?.let { file -> Head.ManifestFile(top.sizes[BackupShape.MANIFEST_NAME] ?: 0) { git.file(file.sha) } }
            val head = Head(top.entries, manifest) { _, sha -> git.folder(sha).entries }
            val read = moment()
            val at = instantText(now())
            val files = try {
                BackupFiles(read, Said(deviceName, at, madeHere(head)))
            } catch (unsound: Unsound) {
                return halted(Halt.Stopped.UNSOUND)
            }
            val made = { sha: String -> Round.Ended(End.Made(Backup(sha, at, read.changeSeq, files.count))) }
            val next = nextBackup(head, files, chosen = commit == over)
            return when (next) {
                Next.Nothing -> made(commit)
                Next.NewerFormat -> halted(Halt.Stopped.NEWER_FORMAT)
                is Next.Ask -> halted(Halt.Asks(next.question, commit))
                is Next.Commit -> {
                    val begun = if (deletionsFirst) null else begunTree(commit, files)
                    val tree = begun ?: Begun(base, next.changes)
                    commit(commit, root, top.entries, files, tree, deletionsFirst, made)
                }
            }
        }

        /** The app made the repository: this phone did, or the one whose backup this goes on with. */
        private fun madeHere(head: Head): Long? {
            val told = (head.backup as? Head.Backup.Said)?.manifest?.madeRepositoryId
            return repository.id.takeIf { repository.made || told == it }
        }

        private fun own(root: Map<String, GitEntry>): GitDatabase.Folder =
            root[BackupShape.FOLDER]?.takeIf { it.isFolder }?.let { git.folder(it.sha) } ?: GitDatabase.Folder(emptyMap(), emptyMap())

        /** Gives an empty repository its first commit, and with it a branch. */
        private fun begun(): Round {
            isLeft()?.let { return it }
            try {
                git.begin(README, README_TEXT, "CampusLife 백업의 자리")
            } catch (_: GitHubTrouble.Invalid) {
                // There is a commit since.
            }
            return Round.Moved
        }

        /** What was made of this backup before, if it goes on from the same [commit], and what is still to be sent. */
        private fun begunTree(commit: String, files: BackupFiles): Begun? {
            val before = partial()?.takeIf { it.parent == commit } ?: return null
            return try {
                val top = own(git.folder(before.tree).entries).entries
                Begun(before.tree, withManifest(changes(top, { _, sha -> git.folder(sha).entries }, files), files))
            } catch (_: GitHubTrouble.Missing) {
                keep(null)
                null
            }
        }

        /** Sends what is left, and has the branch go on from [parent] to it. */
        private fun commit(
            parent: String,
            root: Map<String, GitEntry>,
            top: Map<String, GitEntry>,
            files: BackupFiles,
            begun: Begun,
            deletionsFirst: Boolean,
            made: (commit: String) -> Round,
        ): Round {
            val parts = if (deletionsFirst) begun.left.entries.partition { it.value == null }.toList().map { part -> part.associate { it.toPair() } } else listOf(begun.left)
            var tree = begun.tree
            var done = 0
            tell(done, begun.left.size)
            for (part in parts) {
                val bundles = Bundles(part)
                while (true) {
                    val bundle = bundles.next() ?: break
                    isLeft()?.let { return it }
                    tree = try {
                        treeWith(tree, bundle)
                    } catch (_: GitHubTrouble.Invalid) {
                        keep(null)
                        return Round.MadeOtherwise
                    } catch (trouble: GitHubTrouble) {
                        if (!trouble.isOfSize) throw trouble
                        if (bundles.halve()) continue
                        alone(tree, bundle.single(), trouble)
                    }
                    bundles.went()
                    keep(Partial(parent, tree))
                    done += bundle.size
                    tell(done, begun.left.size)
                }
            }
            if (!isOurs(tree, root, top, files)) {
                keep(null)
                return Round.MadeOtherwise
            }
            isLeft()?.let { return it }
            val next = git.newCommit(tree, parent, "CampusLife 백업: 기록 ${files.count}개")
            isLeft()?.let { return it }
            try {
                git.move(standing.branch, next)
            } catch (_: GitHubTrouble.Invalid) {
                return if (git.head(standing.branch) == parent) halted(Halt.Stopped.BRANCH_REFUSES) else Round.Moved
            }
            return made(next)
        }

        private fun treeWith(base: String, changes: List<Pair<String, ByteArray?>>): String =
            git.newTree(base, changes.map { (path, text) -> path to (text?.let(Put::Text) ?: Put.Nothing) })

        /** A text that does not go through within a tree goes by itself. */
        private fun alone(base: String, change: Pair<String, ByteArray?>, trouble: GitHubTrouble): String {
            val (path, text) = change
            return git.newTree(base, listOf(path to Put.Blob(git.newBlob(text ?: throw trouble))))
        }

        /** Whether [tree] has the very [files], and everything else as it was in [root] and the app's folder [top]. Only then is it a backup. */
        private fun isOurs(tree: String, root: Map<String, GitEntry>, top: Map<String, GitEntry>, files: BackupFiles): Boolean {
            val made = git.folder(tree).entries
            return made - BackupShape.FOLDER == root - BackupShape.FOLDER && own(made).entries == top - files.top.keys - BackupShape.ROWS + files.top
        }
    }

    /** The [tree] to go on from, and what is [left] to be sent. */
    private class Begun(val tree: String, val left: Map<String, ByteArray?>)

    /** Whether a shorter request may come through where this one did not. */
    private val GitHubTrouble.isOfSize: Boolean
        get() = this is GitHubTrouble.Slow || this is GitHubTrouble.Offline || this is GitHubTrouble.Down || this is GitHubTrouble.Forbidden && status == TOO_LARGE

    private companion object {
        /** The first commit, one that is not as it was sent, one that others were quicker than, and once more. */
        const val ROUNDS = 4
        const val TOO_LARGE = 413
        const val README = "${BackupShape.FOLDER}/README.md"
        const val README_TEXT = "이 폴더는 CampusLife 앱이 휴대폰의 기록을 백업하는 자리입니다. 앱이 읽고 쓰므로 여기 있는 파일을 고치거나 지우지 마세요.\n"
    }
}
