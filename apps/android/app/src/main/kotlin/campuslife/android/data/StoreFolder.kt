package campuslife.android.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant

/**
 * The folder [current] of the database, with its -wal and -shm, and what becomes of a damaged one. The platform deletes the
 * files of a database it finds damaged, and they may be all there is of the user's data (D50). Here the folder is renamed as a
 * whole into [aside], which nothing deletes, and the app begins a new database. The originals stay whatever becomes of it
 * ([OwnerDevice.purge]).
 *
 * SQLite takes an empty file, or none, for a database to be made, and so it does a young one whose tables are all in a -wal that is
 * gone or that it cannot read: it makes the tables anew, deletes the -wal and raises nothing. So [made] says that there was one,
 * and a database without tables is damage then.
 */
class StoreFolder(private val current: File, private val aside: File, private val clock: Clock) {
    /** A database moved aside [at], whether the user [read] of it, and whether anything of its rows was [left] to be kept. */
    data class Damaged(val at: Instant, val read: Boolean, val left: Boolean = true)

    val database = File(current, "owner.db")

    /** Written when damage is met while the database is in use, when its files cannot be moved from under it. */
    private val suspect = File(current, "suspect")

    /**
     * On disk before the database first takes a row, and beside the folder, which may be what is lost. It holds the name of the
     * last folder moved aside by then: once another was moved, it is of that one and says nothing of a database to come.
     */
    private val made = File(current.path + "-made")

    /** Whether this process has the database open. */
    @Volatile
    private var opened = false

    /** What was moved aside, the latest first. */
    fun damaged(): List<Damaged> = aside.listFiles().orEmpty()
        .mapNotNull { folder ->
            folder.name.toLongOrNull()?.let { Damaged(Instant.ofEpochMilli(it), File(folder, READ).exists(), left = !File(folder, GONE).exists()) }
        }
        .sortedByDescending { it.at }

    /** The user read of all that was moved aside. */
    fun markRead() {
        for (each in damaged()) File(File(aside, each.at.toEpochMilli().toString()), READ).createNewFile()
    }

    /** Opens the database as the framework does, but for a damaged one. */
    fun openHelperFactory() = SupportSQLiteOpenHelper.Factory { asked ->
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(asked.context)
            .name(asked.name)
            .callback(Keeping(asked.callback))
            .build()
        Settling(FrameworkSQLiteOpenHelperFactory().create(configuration))
    }

    /**
     * Before the database first opens: one that was made and has no tables now is moved aside, and so is one that was in use when
     * damage was met, unless it is whole after all.
     */
    @Synchronized
    private fun settle() {
        when {
            opened -> return
            wasMade() && !hasTables() -> {
                if (File(database.path + "-wal").length() == 0L) File(current.apply { mkdirs() }, GONE).createNewFile()
                moveAside()
            }
            suspect.exists() -> if (isWhole()) Files.delete(suspect.toPath()) else moveAside()
        }
    }

    private fun wasMade(): Boolean = madeAfter()?.let { it >= lastAside() } ?: false

    /** What [made] holds, null when there is none; one that cannot be read still says that there was a database. */
    private fun madeAfter(): Long? {
        if (!made.exists()) return null
        return try {
            made.readText().toLongOrNull()
        } catch (failure: IOException) {
            Log.w(TAG, "$made cannot be read", failure)
            null
        } ?: Long.MAX_VALUE
    }

    private fun noteMade() {
        if (madeAfter() != lastAside()) writeWhole(made, "${lastAside()}")
    }

    /** The name of the last folder moved aside, 0 for none. */
    private fun lastAside(): Long = damaged().firstOrNull()?.at?.toEpochMilli() ?: 0

    private fun hasTables(): Boolean = database.length() > 0 && reads { it.version > 0 }

    private fun isWhole(): Boolean = reads { found ->
        found.rawQuery("PRAGMA integrity_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
    }

    /**
     * What [ask] says of the database, which is opened to be read alone, so that its -wal stays; false for one found damaged. One
     * that cannot be opened for another reason, as with no file handle left, is not said to be damaged: that throws.
     */
    private fun reads(ask: (SQLiteDatabase) -> Boolean): Boolean = try {
        // The handler does nothing where the platform's would delete the files.
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY) {}.use(ask)
    } catch (damaged: SQLiteDatabaseCorruptException) {
        Log.w(TAG, "the database cannot be read", damaged)
        false
    }

    private fun moveAside() {
        Files.createDirectories(aside.toPath())
        // The folder may be what is lost: then an empty one says that it was.
        Files.createDirectories(current.toPath())
        val name = maxOf(clock.millis(), lastAside() + 1).toString()
        Files.move(current.toPath(), File(aside, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
        syncDirectory(aside)
        Files.createDirectory(current.toPath())
        Log.e(TAG, "the database is damaged; it is kept as $aside/$name")
    }

    private inner class Settling(private val helper: SupportSQLiteOpenHelper) : SupportSQLiteOpenHelper by helper {
        override val writableDatabase: SupportSQLiteDatabase
            get() {
                settle()
                return helper.writableDatabase
            }

        override val readableDatabase: SupportSQLiteDatabase
            get() {
                settle()
                return helper.readableDatabase
            }
    }

    private inner class Keeping(private val of: SupportSQLiteOpenHelper.Callback) : SupportSQLiteOpenHelper.Callback(of.version) {
        /** The transaction that makes the tables is on disk too before it is noted that they are made. */
        override fun onConfigure(db: SupportSQLiteDatabase) {
            of.onConfigure(db)
            db.execSQL("PRAGMA synchronous = FULL")
        }

        override fun onCreate(db: SupportSQLiteDatabase) = of.onCreate(db)

        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = of.onUpgrade(db, oldVersion, newVersion)

        override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = of.onDowngrade(db, oldVersion, newVersion)

        override fun onOpen(db: SupportSQLiteDatabase) {
            of.onOpen(db)
            noteMade()
            opened = true
        }

        /** Whoever met the damage is given the failure in any case; one met as the database opens has it opened once more. */
        override fun onCorruption(db: SupportSQLiteDatabase) {
            if (opened) {
                Log.e(TAG, "the database is damaged; it is checked as the app next starts")
                suspect.createNewFile()
                return
            }
            if (db.isOpen) db.close()
            moveAside()
        }
    }

    private companion object {
        const val TAG = "StoreFolder"
        const val READ = "read"

        /** Beside a database moved aside of which nothing was left: no tables, and no -wal they may be in. */
        const val GONE = "gone"
    }
}
