package campuslife.android.data

import android.util.Log
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.concurrent.Callable

@Database(
    entities = [
        SyncMeta::class,
        CachedRow::class,
        OutboxRow::class,
        BlobRow::class,
        LocalCapture::class,
        LocalAttachment::class,
    ],
    version = 1,
)
abstract class CampusLifeDatabase : RoomDatabase() {
    abstract fun syncMeta(): SyncMetaDao

    abstract fun cache(): CacheDao

    abstract fun outbox(): OutboxDao

    abstract fun blobs(): BlobDao

    abstract fun captures(): CaptureDao
}

/** What the app's database does as it opens, for the originals in [files] whose rows it holds (#209). */
internal class OriginalsGuard(private val files: BlobFiles) : RoomDatabase.Callback() {
    /**
     * The platform deletes a corrupt database and makes it anew without a word, so the copies here may be originals
     * whose rows went with it. In the transaction that makes the tables: if the copies cannot be listed, none is made.
     */
    override fun onCreate(db: SupportSQLiteDatabase) {
        val kept = files.keepUnnamed()
        if (kept > 0) Log.w(TAG, "the database was made with $kept copies in the store; they are kept")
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
