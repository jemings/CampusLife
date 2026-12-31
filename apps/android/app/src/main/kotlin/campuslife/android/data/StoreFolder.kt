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
 * SQLite takes an empty file, or none, for a database to be made, deletes the -wal beside it and raises nothing. So [made]
 * says that there was one, and such a file is damage too.
 */
class StoreFolder(private val current: File, private val aside: File, private val clock: Clock) {
    /** A database moved aside [at], and whether the user [read] of it. */
    data class Damaged(val at: Instant, val read: Boolean)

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
        .mapNotNull { folder -> folder.name.toLongOrNull()?.let { Damaged(Instant.ofEpochMilli(it), File(folder, READ).exists()) } }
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
     * Before the database first opens: one that was made and is empty or gone is moved aside, and so is one that was in use when
     * damage was met, unless it is whole after all.
     */
    @Synchronized
    private fun settle() {
        when {
            opened -> return
            wasMade() && database.length() == 0L -> moveAside()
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

    /** One that cannot be opened for another reason, as with no file handle left, is not said to be damaged: that throws. */
    private fun isWhole(): Boolean = try {
        // The handler does nothing where the platform's would delete the files.
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY) {}.use { found ->
            found.rawQuery("PRAGMA integrity_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
        }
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
        override fun onConfigure(db: SupportSQLiteDatabase) = of.onConfigure(db)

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
    }
}
