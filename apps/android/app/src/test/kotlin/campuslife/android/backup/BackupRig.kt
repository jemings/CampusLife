package campuslife.android.backup

import campuslife.android.github.Approval
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubRig
import campuslife.android.github.Repositories
import campuslife.android.github.Unhurried
import campuslife.android.ui.TestClock
import campuslife.owner.BackedRow
import campuslife.owner.Moment
import java.io.File
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The rows of a phone in memory, each write counted as the owner counts them. */
class RowsInMemory {
    val rows = linkedMapOf<Pair<String, String>, BackedRow>()
    var epoch = "20000000-0000-4000-8000-000000000002"
    var seq = 0L

    fun write(entity: String, id: String, text: String = "synthetic") = put(entity, id, """{"id":"$id","text":"$text"}""")

    fun delete(entity: String, id: String) = put(entity, id, null)

    private fun put(entity: String, id: String, data: String?) {
        rows[entity to id] = BackedRow(entity, id, ++seq, data, null, if (entity == "relation") null else "0".repeat(64))
    }

    fun moment() = Moment("20000000-0000-4000-8000-000000000001", epoch, seq, rows.values.toList())
}

/** A phone connected to a repository of a fake GitHub, and the time both live in. */
class BackupRig(val gitHub: FakeGitHub, folder: File) {
    var now: Instant = Instant.parse("2026-03-02T00:00:00Z")
    val clock = TestClock { now }
    private val github = GitHubRig(gitHub, File(folder, "connection"), clock)
    val phone = RowsInMemory()
    val repo = gitHub.repo().also { gitHub.install(it) }
    var elapsedMs = 0L
    val connection: GitHubConnection = github.process(Unhurried(gitHub, ::elapsedMs)).also(github::approved)

    init {
        gitHub.chosen = null
        Repositories(connection.held()).choose("synthetic", repo.id)
        gitHub.chosen = repo.id
        gitHub.asked.clear()
    }

    var over: String? = null
    var partial: Partial? = null
    val told = mutableListOf<Pair<Int, Int>>()

    /** Whether the last run said that there was no backup in the repository. */
    var holdsNone: Boolean? = null

    fun run(moment: () -> Moment = phone::moment, approval: Approval = connection.held()): BackupRun.End =
        BackupRun(approval, moment, clock::instant, "시험용 휴대폰", over, { partial }, { partial = it }, { done, all -> told += done to all }, { holdsNone = it }).run()

    fun made(moment: () -> Moment = phone::moment): Backup = when (val end = run(moment)) {
        is BackupRun.End.Made -> end.backup
        is BackupRun.End.Halted -> throw AssertionError("halted: ${end.why}")
    }

    fun halted(): Halt = (run() as? BackupRun.End.Halted ?: throw AssertionError("it was not halted")).why

    /** The requests since the last time this was asked, and what of them wrote. */
    fun asked(): List<String> = gitHub.asked.toList().also { gitHub.asked.clear() }

    fun writes(): List<String> = asked().filterNot { it.startsWith("GET ") }

    /** The rows a [commit] of the repository has, in one line each, or null where it is not a whole backup. */
    fun rowsOf(commit: String): Set<String>? {
        val files = repo.git.filesOf(commit)
        val manifest = files["campuslife/backup.json"]?.let { Json.parseToJsonElement(it).jsonObject } ?: return null
        val rows = files.filterKeys { it.startsWith("campuslife/rows/") }.values.map { Json.parseToJsonElement(it).jsonObject }
        fun JsonObject.said(name: String) = this[name]?.toString()?.trim('"')
        check(manifest.getValue("rows").jsonPrimitive.content.toInt() == rows.size) { "the manifest counts ${manifest["rows"]} and there are ${rows.size}" }
        return rows.map { "${it.said("entity")} ${it.said("id")} ${it.said("rev")} ${it["data"]}" }.toSet().also {
            check(it.size == rows.size)
        }
    }

    /** What [rowsOf] a backup of the phone as it is now has. */
    fun rows(): Set<String> = phone.rows.values.map { "${it.entity} ${it.id} ${it.rev} ${it.data}" }.toSet()

    val head: String get() = repo.git.history().first()
}
