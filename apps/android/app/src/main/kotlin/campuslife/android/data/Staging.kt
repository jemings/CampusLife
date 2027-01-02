package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import campuslife.owner.BackedRow
import campuslife.owner.Manifest
import java.io.File
import java.io.FileInputStream
import java.util.UUID

/** Makes a database of the rows of a backup beside the one in use, in the folder `root` of its own (D60). */
class Staging(private val context: Context, root: () -> File, private val free: (File) -> Long = File::getUsableSpace) {
    private val root by lazy(root)
    private val folder get() = File(root, "store")

    /** Where the files it is made of are meanwhile. */
    val files get() = File(root, "files")

    /** How many bytes can be written here. A folder that is not there has no room at all. */
    fun room(): Long = free(root.also { it.mkdirs() })

    /** A database that is whole and on disk. Its owner has the count of the backup, in the new [epoch]. */
    class Made(val folder: File, val epoch: String)

    /**
     * Writes the rows that [read] gives one by one, in one transaction; [read] returns once those were all there are. Whatever it throws
     * leaves nothing.
     */
    fun make(read: (take: (BackedRow) -> Unit) -> Manifest): Made {
        folder.deleteRecursively()
        check(folder.mkdirs()) { "cannot make $folder" }
        try {
            val file = File(folder, StoreFolder.DATABASE)
            val epoch = UUID.randomUUID().toString()
            val db = open(file)
            val counted = try {
                db.inTransaction { write(db, epoch, read) }
            } finally {
                db.close()
            }
            check(readBack(file) == counted) { "the database does not say what was written" }
            FileInputStream(file).use { it.fd.sync() }
            syncDirectory(folder)
            return Made(folder, epoch)
        } catch (failure: Throwable) {
            folder.deleteRecursively()
            throw failure
        }
    }

    private fun write(db: CampusLifeDatabase, epoch: String, read: (take: (BackedRow) -> Unit) -> Manifest): Counted {
        var counted = Counted(0, 0)
        val manifest = read { row ->
            put(db, row)
            counted = Counted(counted.records + 1, maxOf(counted.last, row.rev))
        }
        check(counted == Counted(manifest.rows, manifest.changeSeq)) { "a backup was read that is not whole" }
        db.owner().begin(OwnerRow(hubId = manifest.hubId, epoch = epoch, deviceId = UUID.randomUUID().toString(), changeSeq = manifest.changeSeq))
        return counted
    }

    private data class Counted(val records: Long, val last: Long)

    /** In one file, without a -wal. */
    private fun open(file: File): CampusLifeDatabase = Room.databaseBuilder(context, CampusLifeDatabase::class.java, file.path)
        .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
        .addCallback(EveryCommitSynced)
        .build()

    private fun put(db: CampusLifeDatabase, row: BackedRow) {
        val data = row.data
        if (data == null) {
            db.owner().put(TombstoneRow(row.entity, row.id, row.rev, row.purgedAt))
        } else {
            requireReadable(data)
            db.cache().put(CachedRow(row.entity, row.id, row.rev, data))
        }
        row.contentSha256?.let { db.owner().remember(CreatedRow(row.entity, row.id, it)) }
    }

    private fun readBack(file: File): Counted? = StoreFolder.asked(file) { found ->
        found.rawQuery("PRAGMA integrity_check", null).use { check(it.moveToFirst() && it.getString(0) == "ok") { "the database is damaged as it was made" } }
        found.rawQuery(
            "SELECT count(*), COALESCE(max(rev), 0) FROM (SELECT rev FROM entity_cache UNION ALL SELECT rev FROM tombstone)",
            null,
        ).use { it.moveToFirst(); Counted(it.getLong(0), it.getLong(1)) }
    }
}
