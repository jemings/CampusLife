package campuslife.android.data

import android.util.Log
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
    ],
    version = 1,
)
abstract class CampusLifeDatabase : RoomDatabase() {
    abstract fun cache(): CacheDao

    abstract fun outbox(): OutboxDao

    abstract fun captures(): CaptureDao

    abstract fun owner(): OwnerDao
}

/** What the app's database does as it opens, for the originals in [files] whose rows it holds (#209). */
internal class OriginalsGuard(private val files: BlobFiles) : RoomDatabase.Callback() {
    /**
     * A database made where originals are is one whose rows were lost, as with a damaged one moved aside. In the
     * transaction that makes the tables: if the originals cannot be listed, none is made.
     */
    override fun onCreate(db: SupportSQLiteDatabase) {
        val kept = files.keepUnnamed()
        if (kept > 0) Log.w(TAG, "the database was made with $kept originals in the store; they are kept")
    }

    /**
     * The platform's WAL syncs no commit, so a power cut could take rows back whose originals [BlobFiles.put] had put on
     * the disk.
     */
    override fun onOpen(db: SupportSQLiteDatabase) = db.execSQL("PRAGMA synchronous = FULL")

    private companion object {
        const val TAG = "OriginalsGuard"
    }
}

internal fun <T> CampusLifeDatabase.inTransaction(body: () -> T): T = runInTransaction(Callable { body() })
