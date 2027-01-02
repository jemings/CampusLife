package campuslife.android.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** The [commit] of the [repository] a database was restored from, and the [epoch] it began with then. */
data class Origin(val repository: Long, val commit: String, val epoch: String)

/**
 * The folder [current] of the database, with its -wal and -shm, and what becomes of a damaged one. The platform deletes the
 * files of a database it finds damaged, and they may be all there is of the user's data (D50). Here the folder is renamed as a
 * whole into [aside], which nothing deletes, and the app begins a new database. The originals stay whatever becomes of it
 * ([OwnerDevice.purge]).
 *
 * SQLite takes an empty file, or none, for a database to be made, and so it does a young one whose tables are all in a -wal that is
 * gone or that it cannot read: it makes the tables anew, deletes the -wal and raises nothing. So [made] says that there was one,
 * and a database without tables is damage then.
 *
 * Another database takes the place of this one in the same way, before the app next opens it (D60): it is made in [staging], and once it
 * is whole it is renamed to [next]. The start that finds a [next] renames the folder in use into [replaced], which nothing deletes
 * either, and then [next] to [current]. So whichever step a process dies at, the next start finds one database or the other, and
 * never a part of one.
 */
class StoreFolder(
    private val current: File,
    private val aside: File,
    private val replaced: File,
    private val clock: Clock,
    private val move: (from: File, to: File) -> Unit = { from, to -> Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) },
) {
    /** A database moved aside [at], whether the user [read] of it, and whether anything of its rows was [left] to be kept. */
    data class Damaged(val at: Instant, val read: Boolean, val left: Boolean = true)

    /** A database another took the place of [at], and how many [records] it holds. */
    data class Replaced(val at: Instant, val records: Int)

    /** What is known of a database as it goes aside whole: how many [records] it holds and which [originals] its rows name. */
    class Held(val records: Int, val originals: Set<String>)

    val database = File(current, DATABASE)

    private val staged = File(current.path + "-staged")

    /** Where a database is made that is to take the place of this one. What a process that died left there is gone. */
    @get:Synchronized
    val staging: File
        get() {
            begin()
            return staged
        }

    private val next = File(current.path + "-next")

    /** Written when damage is met while the database is in use, when its files cannot be moved from under it. */
    private val suspect = File(current, "suspect")

    /**
     * On disk before the database first takes a row, and beside the folder, which may be what is lost. It holds the name of the
     * last folder moved aside by then: once another was moved, it is of that one and says nothing of a database to come.
     */
    private val made = File(current.path + "-made")

    /** Whether what the process before left was looked at. */
    private var begun = false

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

    /** What others took the place of and holds records, the latest first. */
    fun replaced(): List<Replaced> = replacedFolders()
        .map { folder -> Replaced(Instant.ofEpochMilli(folder.name.toLong()), heldIn(folder)?.records ?: recordsIn(folder)) }
        .filter { it.records > 0 }

    /** The originals the replaced databases name; null where one of them cannot say. */
    fun originalsReplaced(): Set<String>? = replacedFolders().flatMapTo(HashSet()) { (heldIn(it) ?: return null).originals }

    private fun replacedFolders(): List<File> = replaced.listFiles().orEmpty()
        .filter { it.name.toLongOrNull() != null && File(it, DATABASE).exists() }
        .sortedByDescending { it.name.toLong() }

    private fun heldIn(folder: File): Held? = try {
        val said = Json.parseToJsonElement(File(folder, HELD).readText()).jsonObject
        Held(said.getValue("records").jsonPrimitive.int, said.getValue("originals").jsonArray.mapTo(HashSet()) { it.jsonPrimitive.content })
    } catch (failure: IOException) {
        unsaid(folder, failure)
    } catch (failure: IllegalArgumentException) {
        unsaid(folder, failure)
    } catch (failure: NoSuchElementException) {
        unsaid(folder, failure)
    }

    private fun unsaid(folder: File, failure: Exception): Held? {
        Log.w(TAG, "what $folder holds cannot be read: ${failure.javaClass.simpleName}")
        return null
    }

    private fun recordsIn(folder: File): Int = try {
        asked(File(folder, DATABASE)) { found ->
            found.rawQuery("SELECT (SELECT count(*) FROM entity_cache) + (SELECT count(*) FROM tombstone)", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        }
    } catch (failure: SQLiteException) {
        Log.w(TAG, "$folder cannot be opened", failure)
        0
    }

    /** Where the database in use was restored from; null for one that began on this phone. */
    @Synchronized
    fun origin(): Origin? {
        settle()
        return try {
            val said = Json.parseToJsonElement(File(current, ORIGIN).takeIf { it.exists() }?.readText() ?: return null).jsonObject
            Origin(said.getValue("repository").jsonPrimitive.long, said.getValue("commit").jsonPrimitive.content, said.getValue("epoch").jsonPrimitive.content)
        } catch (failure: SerializationException) {
            Log.w(TAG, "where the database is from cannot be read: ${failure.javaClass.simpleName}")
            null
        }
    }

    /**
     * Has the database made in the folder [made], which is of [origin], take the place of this one at the next start; this one holds
     * [held] then. Nothing may be written to this one any more, as it would go aside with it.
     */
    fun replaceWith(made: File, origin: Origin, held: Held) {
        val said = buildJsonObject {
            put("repository", origin.repository)
            put("commit", origin.commit)
            put("epoch", origin.epoch)
        }
        writeWhole(File(made, ORIGIN), said.toString())
        makeNext(made, RESTORED, held)
    }

    /** As [replaceWith], with what another took the place of [at]; false when that is not whole, and nothing is changed. */
    fun bringBack(at: Instant, held: Held): Boolean {
        val folder = File(replaced, at.toEpochMilli().toString())
        if (!isWhole(File(folder, DATABASE))) return false
        makeNext(folder, "", held)
        syncDirectory(replaced)
        return true
    }

    private fun makeNext(folder: File, arrival: String, held: Held) {
        val said = buildJsonObject {
            put("records", held.records)
            put("originals", JsonArray(held.originals.sorted().map(::JsonPrimitive)))
        }
        writeWhole(File(current, HELD), said.toString())
        writeWhole(File(folder, ARRIVING), arrival)
        move(folder, next)
        syncDirectory(next.parentFile!!)
    }

    /** Runs [work] once after another database took the place of the one before, again where a process died over it. It is told whether this one was restored. */
    fun onArrival(work: (isRestored: Boolean) -> Unit) {
        synchronized(this) { settle() }
        val arriving = File(current, ARRIVING)
        if (!arriving.exists()) return
        work(arriving.readText() == RESTORED)
        Files.deleteIfExists(arriving.toPath())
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
     * Before the database first opens: what the process before had ready is put in place; one that was made and has no tables now is
     * moved aside, and so is one that was in use when damage was met, unless it is whole after all.
     */
    @Synchronized
    private fun settle() {
        if (opened) return
        begin()
        when {
            wasMade() && !hasTables() -> {
                if (File(database.path + "-wal").length() == 0L) File(current.apply { mkdirs() }, GONE).createNewFile()
                moveAside()
            }
            suspect.exists() -> if (isWhole(database)) Files.delete(suspect.toPath()) else moveAside()
        }
    }

    /** Once in a process, before anything is made that is to take the place of the database. */
    private fun begin() {
        if (begun) return
        takeNext()
        staged.deleteRecursively()
        Files.deleteIfExists(File(current, HELD).toPath())
        begun = true
    }

    private fun takeNext() {
        if (!next.exists()) return
        if (current.exists()) {
            Files.createDirectories(replaced.toPath())
            val last = replaced.listFiles().orEmpty().mapNotNull { it.name.toLongOrNull() }.maxOrNull() ?: 0
            move(current, File(replaced, maxOf(clock.millis(), last + 1).toString()))
            syncDirectory(replaced)
            syncDirectory(current.parentFile!!)
        }
        move(next, current)
        syncDirectory(current.parentFile!!)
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

    private fun hasTables(): Boolean = database.length() > 0 && reads(database) { it.version > 0 }

    private fun isWhole(database: File): Boolean = reads(database) { found ->
        found.rawQuery("PRAGMA integrity_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
    }

    /**
     * What [ask] says of the [database], which is opened to be read alone, so that its -wal stays; false for one found damaged. One
     * that cannot be opened for another reason, as with no file handle left, is not said to be damaged: that throws.
     */
    private fun reads(database: File, ask: (SQLiteDatabase) -> Boolean): Boolean = try {
        asked(database, ask)
    } catch (damaged: SQLiteDatabaseCorruptException) {
        Log.w(TAG, "the database cannot be read", damaged)
        false
    }

    private fun moveAside() {
        Files.createDirectories(aside.toPath())
        // The folder may be what is lost: then an empty one says that it was.
        Files.createDirectories(current.toPath())
        val name = maxOf(clock.millis(), lastAside() + 1).toString()
        move(current, File(aside, name))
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

    internal companion object {
        private const val TAG = "StoreFolder"
        const val DATABASE = "owner.db"

        /** What [ask] gives of the [database], which is opened to be read alone and is left as it is, a damaged one too. */
        fun <T> asked(database: File, ask: (SQLiteDatabase) -> T): T =
            // The handler does nothing where the platform's would delete the files.
            SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY) {}.use(ask)

        /** Beside a database that was restored: its [Origin]. */
        private const val ORIGIN = "origin.json"

        /** Beside a database that another takes the place of: what it holds. */
        private const val HELD = "held.json"

        /** Beside a database that took the place of another, until what goes with that is done ([onArrival]). */
        private const val ARRIVING = "arriving"
        private const val RESTORED = "restored"
        private const val READ = "read"

        /** Beside a database moved aside of which nothing was left: no tables, and no -wal they may be in. */
        private const val GONE = "gone"
    }
}
