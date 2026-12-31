package campuslife.android.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.concurrent.Callable

/** The tables of the owner (D50): packages/api-contracts/owner/owner.sql says what each holds here. */
@Database(
    entities = [
        CachedRow::class,
        OutboxRow::class,
        LocalCapture::class,
        LocalAttachment::class,
        OwnerRow::class,
        TombstoneRow::class,
        CreatedRow::class,
        LookRow::class,
        PurgedBlob::class,
    ],
    version = 1,
)
abstract class CampusLifeDatabase : RoomDatabase() {
    abstract fun cache(): CacheDao

    abstract fun outbox(): OutboxDao

    abstract fun captures(): CaptureDao

    abstract fun owner(): OwnerDao
}

/**
 * Has every commit on disk before it returns, as the originals are ([BlobFiles.put]): the platform's WAL syncs none, so a power
 * cut could take back rows the user was told of. And has what a row said written over as it goes, which a platform may leave in
 * the pages the database keeps free (D53).
 */
internal object EveryCommitSynced : RoomDatabase.Callback() {
    override fun onOpen(db: SupportSQLiteDatabase) {
        db.execSQL("PRAGMA synchronous = FULL")
        // It is of one connection, and the platform asks a reader what gives a row back, but in a transaction the one that writes.
        db.beginTransactionNonExclusive()
        try {
            db.query("PRAGMA secure_delete = ON").use { it.moveToFirst() }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}

internal fun <T> CampusLifeDatabase.inTransaction(body: () -> T): T = runInTransaction(Callable { body() })
