package campuslife.android.backup

import campuslife.android.data.CachedRow
import campuslife.android.data.CreatedRow
import campuslife.android.data.Origin
import campuslife.android.data.OwnerMoments
import campuslife.android.data.Phone
import campuslife.android.data.TombstoneRow
import campuslife.android.data.ask
import campuslife.android.data.inTransaction
import campuslife.android.github.FakeGitHub
import java.io.File

/** A phone with a store of its own that backs up to a repository of [gitHub], and the same one as its next [process] finds it. */
internal class PhoneRig(gitHub: FakeGitHub, private val folder: File) : AutoCloseable {
    val net = BackupRig(gitHub, folder)
    val phone = Phone(File(folder, "phone").also { it.mkdirs() })
    val moments = OwnerMoments(phone.owner).also { phone.owner.identity() }
    val notesFile = File(folder, "notes")

    /** How often the user was told that there was no backup, and whether that still stands. */
    class Notice : LateNotice {
        var allowed = true
        var told = 0
        var stands = false

        override fun tell(): Boolean = allowed.also {
            if (it) {
                told++
                stands = true
            }
        }

        override fun over() {
            stands = false
        }
    }

    val notice = Notice()
    var elapsedMs = 0L
    val slept = mutableListOf<Long>()
    var connection = net.connection

    /** Where the rows were restored from, if they were. */
    var origin: Origin? = null
    var backups = process()

    fun process() = Backups(connection, moments, BackupNotesFile(notesFile), net.clock, { elapsedMs }, { "시험용 휴대폰" }, notice, { origin }) { ms ->
        slept += ms
        elapsedMs += ms
    }

    val epoch: String get() = phone.db.ask("SELECT epoch FROM owner").single().single()!!

    val notes: BackupNotes? get() = BackupNotesFile(notesFile).read(net.repo.id)

    fun write(id: String, text: String = "synthetic", entity: String = "item") = phone.db.inTransaction {
        phone.db.owner().countUp()
        phone.db.cache().put(CachedRow(entity, id, phone.db.owner().changeSeq(), """{"id":"$id","text":"$text"}"""))
        if (phone.db.owner().createdContent(entity, id) == null) phone.db.owner().remember(CreatedRow(entity, id, "0".repeat(64)))
    }

    fun delete(id: String, entity: String = "item") = phone.db.inTransaction {
        phone.db.owner().countUp()
        phone.db.cache().remove(entity, id)
        phone.db.owner().put(TombstoneRow(entity, id, phone.db.owner().changeSeq(), null))
    }

    fun rows(): Set<String> = phone.db.ask("SELECT entity, id, rev, data FROM entity_cache UNION ALL SELECT entity, id, rev, NULL FROM tombstone").map { it.joinToString(" ") }.toSet()

    fun backedUp(): Set<String>? = net.rowsOf(net.head)

    override fun close() = phone.close()
}
