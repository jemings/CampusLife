package campuslife.android.backup

import android.util.Log
import campuslife.android.data.writeWhole
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Unfit
import campuslife.android.github.flagOrNull
import campuslife.android.github.members
import campuslife.android.github.number
import campuslife.android.github.numberOrNull
import campuslife.android.github.text
import campuslife.android.github.textOrNull
import campuslife.owner.Question
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * How the backups to one [repository] stand. Nothing here decides what is written there: the next backup compares the files. Lost, it
 * is as at the beginning, where nothing is known of a backup, and the next one fills it in. Times are the phone's clock in ms.
 */
data class BackupNotes(
    val repository: Long,
    /** From when on the days without a backup count: the last one that was whole, or when the phone began with the repository. */
    val countedFrom: Long,
    val last: Backup? = null,
    /** A try looked into the repository and found no backup, and made none since. */
    val holdsNone: Boolean = false,
    /** Of the repositories before this one, and of this one before the connection to it was ended. */
    val before: Before = Before.NONE,
    val halt: Halt? = null,
    /** The owner's change_seq and the time of the last try, whatever came of it. */
    val triedSeq: Long? = null,
    val triedAt: Long? = null,
    /** From when on a change waits to be backed up. */
    val waitsSince: Long? = null,
    val partial: Partial? = null,
    /** The commit the user chose to go on from. */
    val over: String? = null,
    val quiet: Quiet? = null,
    /** There was no backup for long, and [told] that the user was told. */
    val late: Boolean = false,
    val told: Boolean = false,
    /** Of which rows this is: the epoch they began with as they were restored, null for those that began on this phone. */
    val store: String? = null,
) {
    /** GitHub wants no request from [from] to [until]. */
    data class Quiet(val from: Long, val until: Long)
}

/** Whether there is a backup in a repository that the phone does not back up to now. */
enum class Before {
    NONE,

    /** No answer of GitHub's said so, and none ruled it out. */
    UNKNOWN,
    ONE,
}

/** Keeps the [BackupNotes] in [file]. */
class BackupNotesFile(private val file: File) {
    /** What was kept of [repository]; null when that is nothing, or cannot be read. */
    fun read(repository: Long): BackupNotes? = try {
        kept()?.takeIf { it.numberOrNull("repository") == repository }?.let(::notesOf)
    } catch (failure: IOException) {
        unreadable(failure)
    } catch (failure: IllegalArgumentException) {
        unreadable(failure)
    } catch (failure: GitHubTrouble) {
        unreadable(failure)
    }

    /** Whether there is a backup in any repository, as far as this was kept; what cannot be read may say so. */
    fun before(): Before = try {
        kept()?.let {
            when {
                "last" in it -> Before.ONE
                it.flagOrNull("holds_none") == false -> maxOf(it.before(), Before.UNKNOWN)
                else -> it.before()
            }
        } ?: Before.NONE
    } catch (_: IOException) {
        Before.ONE
    } catch (_: IllegalArgumentException) {
        Before.ONE
    } catch (_: GitHubTrouble) {
        Before.ONE
    }

    private fun kept(): JsonObject? = if (file.exists()) Json.parseToJsonElement(file.readText()).members() else null

    private fun unreadable(failure: Exception): BackupNotes? {
        Log.w(TAG, "how the backup stands cannot be read: ${failure.javaClass.simpleName}")
        return null
    }

    /** Throws [IOException] when it is not on the disk. */
    fun write(notes: BackupNotes) = write(jsonOf(notes))

    private fun write(kept: JsonObject) = try {
        writeWhole(file, kept.toString())
    } catch (failure: IllegalStateException) {
        throw IOException("the notes were not replaced", failure)
    }

    /** Keeps nothing but what is known [before]. Throws [IOException] when that is not on the disk. */
    fun forget() {
        val before = before()
        if (before == Before.NONE) file.delete() else write(buildJsonObject { put(before) })
    }

    private fun JsonObjectBuilder.put(before: Before) {
        put("had_one", before == Before.ONE)
        put("may_have_had_one", before == Before.UNKNOWN)
    }

    private fun JsonObject.before(): Before = when {
        flagOrNull("had_one") == true -> Before.ONE
        flagOrNull("may_have_had_one") == true -> Before.UNKNOWN
        else -> Before.NONE
    }

    private fun jsonOf(notes: BackupNotes) = buildJsonObject {
        put("repository", notes.repository)
        put("counted_from", notes.countedFrom)
        notes.store?.let { put("store", it) }
        notes.last?.let {
            putJsonObject("last") {
                put("commit", it.commit)
                put("at", it.at)
                put("change_seq", it.changeSeq)
                put("rows", it.rows)
                put("epoch", it.epoch)
            }
        }
        put("holds_none", notes.holdsNone)
        put(notes.before)
        when (val halt = notes.halt) {
            null -> Unit
            is Halt.Asks -> {
                put("asks", halt.question.name)
                put("commit", halt.commit)
            }
            is Halt.Unfit -> put("unfit", halt.why.name)
            is Halt.Stopped -> put("stopped", halt.name)
            is Halt.Passing -> put("passing", halt.name)
        }
        notes.triedSeq?.let { put("tried_seq", it) }
        notes.triedAt?.let { put("tried_at", it) }
        notes.waitsSince?.let { put("waits_since", it) }
        notes.partial?.let {
            putJsonObject("partial") {
                put("parent", it.parent)
                put("tree", it.tree)
            }
        }
        notes.over?.let { put("over", it) }
        notes.quiet?.let {
            put("quiet_from", it.from)
            put("quiet_until", it.until)
        }
        put("late", notes.late)
        put("told", notes.told)
    }

    private fun notesOf(kept: JsonObject): BackupNotes {
        val quietFrom = kept.numberOrNull("quiet_from")
        return BackupNotes(
            repository = kept.number("repository"),
            countedFrom = kept.number("counted_from"),
            store = kept.textOrNull("store"),
            last = kept["last"]?.members()?.let { Backup(it.text("commit"), it.text("at"), it.number("change_seq"), it.number("rows").toInt(), it.text("epoch")) },
            holdsNone = kept.flagOrNull("holds_none") ?: false,
            before = kept.before(),
            halt = kept.textOrNull("asks")?.let { Halt.Asks(Question.valueOf(it), kept.text("commit")) }
                ?: kept.textOrNull("unfit")?.let { Halt.Unfit(Unfit.valueOf(it)) }
                ?: kept.textOrNull("stopped")?.let(Halt.Stopped::valueOf)
                ?: kept.textOrNull("passing")?.let(Halt.Passing::valueOf),
            triedSeq = kept.numberOrNull("tried_seq"),
            triedAt = kept.numberOrNull("tried_at"),
            waitsSince = kept.numberOrNull("waits_since"),
            partial = kept["partial"]?.members()?.let { Partial(it.text("parent"), it.text("tree")) },
            over = kept.textOrNull("over"),
            quiet = quietFrom?.let { BackupNotes.Quiet(it, kept.number("quiet_until")) },
            late = kept.flagOrNull("late") ?: false,
            told = kept.flagOrNull("told") ?: false,
        )
    }

    private companion object {
        const val TAG = "BackupNotes"
    }
}
