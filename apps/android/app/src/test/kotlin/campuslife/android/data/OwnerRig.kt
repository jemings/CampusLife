package campuslife.android.data

import android.content.Context
import android.database.Cursor
import android.database.CursorWrapper
import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import campuslife.android.AppGraph
import campuslife.wire.CaptureCommit
import campuslife.wire.CommitCapture
import campuslife.wire.Mutation
import campuslife.wire.MutationSerializer
import campuslife.wire.wireJson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** An empty database of the app in memory, whose DAOs a test may ask on any thread. */
internal fun memoryDatabase(): CampusLifeDatabase =
    Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java).allowMainThreadQueries().build()

/** The owner of [db], whose originals are in [files] and whose phone has run [elapsed] ms. */
internal fun ownerOf(
    db: CampusLifeDatabase,
    files: BlobFiles = BlobFiles(emptyFolder()),
    clock: Clock = Clock.systemUTC(),
    elapsed: () -> Long = { 0 },
) = OwnerDevice(db, files, clock, elapsed)

/** The seams of the app over an owner of [db] that keeps no original. */
internal fun UserData(db: CampusLifeDatabase, wrote: () -> Unit = {}) = UserData(ownerOf(db), wrote)

internal fun Recalls(db: CampusLifeDatabase) = Recalls(ownerOf(db), UserData(db))

internal fun CardMaker(db: CampusLifeDatabase) = CardMaker(ownerOf(db), UserData(db))

internal fun Review(db: CampusLifeDatabase, files: BlobFiles = BlobFiles(emptyFolder())) = Review(ownerOf(db, files), files)

/** The time on a phone as a test sets it: what the user's clock says, and how long the phone has run since it started. */
internal class PhoneTime(@Volatile var now: Instant = Instant.parse("2026-03-02T01:00:00Z")) : Clock() {
    @Volatile
    var elapsedMs = 1_000L

    /** Time passes and the phone runs. */
    fun pass(time: Duration) {
        now += time
        elapsedMs += time.toMillis()
    }

    /** The phone is off for [time] and starts again. */
    fun off(time: Duration) {
        now += time
        elapsedMs = 0
    }

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)
}

/**
 * The store of a phone in [folder], opened as the app opens it; another over the same folder is what the next process finds.
 * [onStatement] hears of each statement right before the database runs it.
 */
internal class Phone(
    val folder: File,
    val time: PhoneTime = PhoneTime(),
    move: (from: File, to: File) -> Unit = { from, to -> check(from.renameTo(to)) { "$from was not renamed" } },
    private val onStatement: () -> Unit = {},
) : AutoCloseable {
    /** The originals, of which one test may see a delete begin, and have it fail. */
    class Originals(dir: File) : BlobFiles(dir) {
        var beforeDrop: (String) -> Unit = {}
        var failing: String? = null

        override fun drop(name: String) {
            beforeDrop(name)
            if (name == failing) throw IOException("the file $name is held")
            super.drop(name)
        }
    }

    /** The -wal cannot be emptied into the database's file, as on a full disk. */
    @Volatile
    var logFails = false

    /** Runs once the -wal was emptied, before the owner does anything more. */
    var afterLog: () -> Unit = {}

    private inner class Filling(private val helper: SupportSQLiteOpenHelper) : SupportSQLiteOpenHelper by helper {
        override val writableDatabase: SupportSQLiteDatabase
            get() = object : SupportSQLiteDatabase by helper.writableDatabase {
                override fun query(query: SupportSQLiteQuery): Cursor {
                    if (logFails && "wal_checkpoint" in query.sql) throw SQLiteFullException("disk full")
                    val answer = helper.writableDatabase.query(query)
                    return if ("wal_checkpoint" !in query.sql) answer else object : CursorWrapper(answer) {
                        override fun close() {
                            super.close()
                            afterLog()
                        }
                    }
                }
            }
    }

    val blobs = File(folder, AppGraph.BLOBS)
    val store = StoreFolder(File(folder, AppGraph.STORE), File(folder, AppGraph.DAMAGED_STORES), File(folder, AppGraph.REPLACED_STORES), time, move)
    val files = Originals(blobs)
    val db: CampusLifeDatabase = Room.databaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java, store.database.path)
        .openHelperFactory { Filling(store.openHelperFactory().create(it)) }
        .addCallback(EveryCommitSynced)
        .setQueryCallback({ _, _ -> onStatement() }, Runnable::run)
        .allowMainThreadQueries()
        .build()
    val owner = OwnerDevice(db, files, time, { time.elapsedMs }, store::originalsReplaced)
    val captures = Captures(owner, files, time)
    val items = UserData(owner)

    /** The names of the originals there are, and of whatever else is with them. */
    fun stored(): Set<String> = blobs.list().orEmpty().toSet()

    override fun close() = db.close()
}

/** A purge of one original with nothing asked first. */
internal fun OwnerDevice.purge(sha256: String) = purge(setOf(sha256))

/** Everything the rows of the owner say, table by table, but for the times of the answers and the looks. */
internal fun CampusLifeDatabase.everything(): Map<String, List<List<String?>>> = mapOf(
    "entity_cache" to ask("SELECT entity, id, rev, data FROM entity_cache ORDER BY entity, id"),
    "tombstone" to ask("SELECT entity, id, rev, purged_at FROM tombstone ORDER BY entity, id"),
    "created_content" to ask("SELECT entity, id, content_sha256 FROM created_content ORDER BY entity, id"),
    "mutation_outbox" to ask("SELECT seq, mutation_id, op, entity, entity_id, body, state, result FROM mutation_outbox ORDER BY seq"),
    "local_capture" to ask("SELECT id, seal, draft FROM local_capture ORDER BY id"),
    "local_attachment" to ask("SELECT id, capture_id, position, sha256, body FROM local_attachment ORDER BY id"),
    "owner" to ask("SELECT change_seq FROM owner"),
)

/**
 * Has the owner hold the row [data] of [entity] under the next rev with no Mutation of this phone, as another device's write or
 * a restore leaves one. Returns its id.
 */
internal fun CampusLifeDatabase.hold(data: String, entity: String = "item"): String = inTransaction {
    ownerOf(this).identity()
    owner().countUp()
    val rev = owner().changeSeq()
    val row = wireJson.parseToJsonElement(data).jsonObject
    val id = row.getValue("id").jsonPrimitive.content
    cache().put(CachedRow(entity, id, rev, JsonObject(if ("rev" in row) row + ("rev" to JsonPrimitive(rev)) else row).toString()))
    id
}

/** Takes every row away. */
internal fun CampusLifeDatabase.lose() = inTransaction { ask("SELECT entity, id FROM entity_cache").forEach { (entity, id) -> cache().remove(entity!!, id!!) } }

/** The Mutations the owner has answered and keeps, in their order. */
internal fun CampusLifeDatabase.applied(): List<Mutation> = outbox().all().map { wireJson.decodeFromString(MutationSerializer, it.body) }

/** The Captures the owner took, as they were given to it, in their order. */
internal fun CampusLifeDatabase.commits(): List<CaptureCommit> = applied().filterIsInstance<CommitCapture>().map { it.capture }

/** Every Capture there is, the last made first. */
internal fun Captures.listed(): List<Captures.Listed> = runBlocking { observeRecent(Int.MAX_VALUE).first() }

private fun emptyFolder(): File = Files.createTempDirectory("originals").toFile().apply { deleteOnExit() }

/** What [sql] gives, a list of columns for each row. */
internal fun CampusLifeDatabase.ask(sql: String): List<List<String?>> = query(sql, null).use(Cursor::rows)

internal fun Cursor.rows(): List<List<String?>> = buildList {
    while (moveToNext()) add((0 until columnCount).map { if (isNull(it)) null else getString(it) })
}

/** What owner/owner.sql says always holds and this database breaks, a line each; that of the Outbox is contentOfWhatIsGone. */
internal fun CampusLifeDatabase.broken(): List<String> {
    val revs = "SELECT entity, id, rev FROM entity_cache UNION ALL SELECT entity, id, rev FROM tombstone"
    return ask("SELECT entity, id FROM entity_cache INTERSECT SELECT entity, id FROM tombstone").map { "$it is there and deleted" } +
        ask("SELECT rev, COUNT(*) FROM ($revs) GROUP BY rev HAVING COUNT(*) > 1").map { "$it: a rev and how many rows have it" } +
        ask("SELECT change_seq, (SELECT COALESCE(MAX(rev), 0) FROM ($revs)) AS last FROM owner WHERE change_seq <> last").map { "$it: the change_seq and the last rev" }
}
