package campuslife.android.data

import android.database.Cursor
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** A database that cannot be read is never deleted (D50): it is put aside whole, and the user can be told. */
@RunWith(AndroidJUnit4::class)
class StoreFolderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val time = PhoneTime()
    private var phone: Phone? = null
    private val current get() = File(folder.root, AppGraph.STORE)
    private val aside get() = File(folder.root, AppGraph.DAMAGED_STORES)
    private val made get() = File(folder.root, "${AppGraph.STORE}-made")

    private fun start(): Phone {
        phone?.close()
        return Phone(folder.root, time).also { phone = it }
    }

    @After
    fun close() {
        phone?.close()
    }

    private fun Phone.course(title: String): String = items.create(ItemData(ItemKind.COURSE, title, fields = CourseFields().toJson()))

    private fun folders(): List<File> = aside.listFiles().orEmpty().sortedBy { it.name }

    /** Leaves the files of [dying] as its process does that dies, the -wal beside the database. */
    private fun leave(dying: Phone) {
        val files = current.listFiles().orEmpty().filterNot { it.name.endsWith("-shm") }.associate { it.name to it.readBytes() }
        dying.close()
        phone = null
        assertTrue("$files", files.keys.containsAll(setOf("owner.db", "owner.db-wal")))
        for (file in current.listFiles().orEmpty()) file.delete()
        for ((name, bytes) in files) File(current, name).writeBytes(bytes)
    }

    /** A database with 50 courses left by a process that died; returns the rows its -wal holds. */
    private fun leaveDying(): List<String> {
        val dying = start()
        repeat(50) { dying.course("과목 $it") }
        leave(dying)
        val wal = File(current, "owner.db-wal").readText()
        return (0 until 50).map { "\"title\":\"과목 $it\"" }.filter { it in wal }.also { assertTrue("no row is in the -wal alone", it.isNotEmpty()) }
    }

    /** SQLite may bring the -wal into the file and delete it as it closes a file it cannot read; the rows are there then. */
    @Test
    fun `a database that does not open is put aside with all its files hold`() {
        val rows = leaveDying()
        val file = File(current, "owner.db")
        file.writeBytes("이것은 데이터베이스가 아닙니다".repeat(200).toByteArray())

        val next = start()
        next.course("새 과목")

        val kept = folders().single()
        assertEquals("${time.now.toEpochMilli()}", kept.name)
        val held = kept.listFiles().orEmpty().joinToString { it.readText() }
        assertEquals("of the rows in the -wal, in ${kept.list().orEmpty().toList()}", emptyList<String>(), rows.filter { it !in held })
        assertEquals(1, next.items.items().size)
        assertEquals(listOf(StoreFolder.Damaged(time.now, read = false)), next.store.damaged())
    }

    /** SQLite makes a new database of an empty file, or of none, and deletes the -wal beside it, with no error. */
    @Test
    fun `a database that is empty or gone is put aside with its -wal, and told of`() {
        for ((n, database) in listOf(ByteArray(0), null).withIndex()) {
            val rows = leaveDying()
            val file = File(current, "owner.db")
            if (database == null) assertTrue(file.delete()) else file.writeBytes(database)
            time.pass(Duration.ofDays(1))

            val next = start()
            assertEquals(emptyList<UserData.ItemView>(), next.items.items())

            assertEquals(n + 1, next.store.damaged().size)
            assertEquals("the -wal is kept", StoreFolder.Damaged(time.now, read = false, left = true), next.store.damaged().first())
            val held = File(folders().last(), "owner.db-wal").readText()
            assertEquals("of the rows in the -wal", emptyList<String>(), rows.filter { it !in held })
        }
    }

    /** Until SQLite first brings the -wal into the file, the tables too are in it alone, and what is left passes for a new database. */
    @Test
    fun `a young database whose -wal is gone or cannot be read is put aside and told of, and so is the next`() {
        val gone = { wal: File -> assertTrue(wal.delete()) }
        val wrong = { wal: File -> wal.writeBytes(wal.readBytes().also { it[17] = (it[17].toInt() xor 1).toByte() }) }
        var young = start()
        for ((n, damage) in listOf(gone, wrong, gone).withIndex()) {
            young.course("과목 $n")
            leave(young)
            damage(File(current, "owner.db-wal"))
            val left = current.listFiles().orEmpty().associate { it.name to it.readBytes().toList() }
            time.pass(Duration.ofDays(1))

            young = start()
            assertEquals(emptyList<UserData.ItemView>(), young.items.items())

            assertEquals("damage $n", n + 1, young.store.damaged().size)
            assertEquals("damage $n", damage === wrong, young.store.damaged().first().left)
            val kept = folders().last().listFiles().orEmpty().associate { it.name to it.readBytes().toList() }
            assertEquals("damage $n", left, kept.filterKeys(left::containsKey))
        }
    }

    /** A note cut short, or one of no process that wrote it. */
    @Test
    fun `a note of the database that cannot be read still says that there was one`() {
        for ((n, note) in listOf("", "x").withIndex()) {
            start().owner.identity()
            phone!!.close()
            made.writeText(note)
            for (file in current.listFiles().orEmpty()) assertTrue(file.delete())
            time.pass(Duration.ofDays(1))

            assertEquals(n + 1, start().also { it.owner.identity() }.store.damaged().size)
        }
    }

    @Test
    fun `a database that is gone with all its files, its folder too, is told of`() {
        start().course("과목")
        phone!!.close()
        for (file in current.listFiles().orEmpty()) assertTrue(file.delete())
        assertEquals(listOf(false), start().also { it.owner.identity() }.store.damaged().map { it.left })

        phone!!.close()
        time.pass(Duration.ofDays(1))
        assertTrue(current.deleteRecursively())
        assertEquals(listOf(false, false), start().also { it.owner.identity() }.store.damaged().map { it.left })
    }

    @Test
    fun `a whole database is never put aside, and keeps its rows through every start`() {
        start().course("과목")
        repeat(3) { assertEquals(1, start().items.items().size) }

        assertEquals(emptyList<File>(), folders())
        assertEquals(emptyList<StoreFolder.Damaged>(), phone!!.store.damaged())
    }

    @Test
    fun `each damaged database gets a folder of its own, though the clock stands or went back`() {
        for (at in listOf(Duration.ZERO, Duration.ZERO, Duration.ofDays(-3))) {
            time.now += at
            start().owner.identity()
            phone!!.close()
            for (file in current.listFiles().orEmpty()) file.delete()
            File(current, "owner.db").writeText("x".repeat(8192))
            start().owner.identity()
        }

        assertEquals(3, folders().size)
        assertTrue(folders().all { File(it, "owner.db").readText().startsWith("xxx") })
        assertEquals(3, phone!!.store.damaged().map { it.at }.toSet().size)
    }

    @Test
    fun `the user reads of it once, and a later one is told of again`() {
        start().owner.identity()
        phone!!.close()
        File(current, "owner.db").writeText("x".repeat(8192))
        start().owner.identity()
        phone!!.store.markRead()
        assertEquals(listOf(true), start().store.damaged().map { it.read })

        phone!!.close()
        time.pass(Duration.ofDays(1))
        File(current, "owner.db").writeText("y".repeat(8192))
        start().owner.identity()

        assertEquals("the latest first", listOf(false, true), phone!!.store.damaged().map { it.read })
    }

    /** The file opens, and a query meets the damage. */
    @Test
    fun `damage met while the database is in use loses nothing then, and has it put aside as the app next starts`() {
        val used = start()
        repeat(400) { used.course("과목 $it") }
        used.close()
        val file = File(current, "owner.db")
        val bytes = file.readBytes()
        // The pages of the rows, and not those Room reads as it opens the database.
        val pages = (0 until bytes.size step PAGE).filter { "과목" in String(bytes, it, PAGE) }
        for (page in pages) bytes.fill(0x5a, page, page + PAGE)
        file.writeBytes(bytes)

        val hurt = start()
        assertThrows(SQLiteException::class.java) { hurt.items.items() }
        assertEquals("it is still in use", emptyList<File>(), folders())
        assertTrue(file.exists())

        val next = start()
        next.course("새 과목")

        assertTrue("the damaged file is not kept as it was", File(folders().single(), "owner.db").readBytes().contentEquals(bytes))
        assertEquals(1, next.items.items().size)
        assertEquals(1, next.store.damaged().size)
    }

    /** What a process wrote last may be in the -wal alone, and the check of a suspected database leaves it there. */
    @Test
    fun `a suspected database is put aside with the rows only its -wal holds`() {
        val rows = leaveDying()
        File(current, "owner.db").writeBytes("이것은 데이터베이스가 아닙니다".repeat(200).toByteArray())
        File(current, "suspect").createNewFile()

        start().owner.identity()

        val held = folders().single().listFiles().orEmpty().joinToString { it.readText() }
        assertEquals("in ${folders().single().list().orEmpty().toList()}", emptyList<String>(), rows.filter { it !in held })
    }

    /** A suspicion alone puts nothing aside: a database that reads whole after all goes on. */
    @Test
    fun `a database suspected and whole goes on with its rows`() {
        start().course("과목")
        phone!!.close()
        File(current, "suspect").createNewFile()

        assertEquals(1, start().items.items().size)

        assertEquals(emptyList<File>(), folders())
        assertFalse(File(current, "suspect").exists())
    }

    /** What cannot be opened for another reason is not said to be damaged: a folder in the way of the file is one. */
    @Test
    fun `a suspected database that cannot be opened for another reason stays where it is`() {
        assertTrue(File(current, "owner.db/in the way").mkdirs())
        File(current, "suspect").createNewFile()

        assertThrows(SQLiteException::class.java) { start().owner.identity() }

        assertEquals(emptyList<File>(), folders())
        assertTrue(File(current, "owner.db/in the way").isDirectory)
    }

    /** The disk as each step of the first start leaves it: the folder, the empty file SQLite makes, the tables, the note of it. */
    @Test
    fun `a first start is no damage, wherever it died`() {
        leave(start().also { it.owner.identity() })
        val young = current.listFiles().orEmpty().associate { it.name to it.readBytes() }
        start().owner.identity()
        phone!!.close()
        val whole = File(current, "owner.db").readBytes()
        val steps = listOf<() -> Unit>(
            {},
            { current.mkdirs() },
            { current.mkdirs(); File(current, "owner.db").createNewFile() },
            { current.mkdirs(); File(current, "owner.db").writeBytes(young.getValue("owner.db")) },
            { current.mkdirs(); for ((name, bytes) in young) File(current, name).writeBytes(bytes) },
            { current.mkdirs(); for ((name, bytes) in young) File(current, name).writeBytes(bytes); made.writeText("0") },
            { current.mkdirs(); File(current, "owner.db").writeBytes(whole) },
            { current.mkdirs(); File(current, "owner.db").writeBytes(whole); File(made.path + ".partial").writeText("") },
        )
        for ((n, left) in steps.withIndex()) {
            assertTrue(current.deleteRecursively() && made.delete())
            left()

            leave(start().also { it.course("과목") })

            assertEquals("died after step $n", 1, start().items.items().size)
            assertEquals("died after step $n", emptyList<StoreFolder.Damaged>(), phone!!.store.damaged())
            phone!!.close()
        }
    }

    /** The disk as each step of putting a database aside leaves it, up to the note of the new one. */
    @Test
    fun `a damaged database is told of once, wherever its putting aside died, and so is the next`() {
        start().owner.identity()
        phone!!.close()
        val whole = File(current, "owner.db").readBytes()
        val note = made.readText()
        val putAside = { assertTrue(File(aside, "1").mkdirs() && File(File(aside, "1"), "owner.db").createNewFile()) }
        val steps = listOf<() -> Unit>(
            { File(current, "owner.db").createNewFile() },
            { File(current, "owner.db").createNewFile(); aside.mkdirs() },
            { File(current, "gone").createNewFile() },
            { putAside(); current.delete() },
            { putAside() },
            { putAside(); File(current, "owner.db").createNewFile() },
            { putAside(); File(current, "owner.db").writeBytes(whole) },
            { putAside(); File(current, "owner.db").writeBytes(whole); File(made.path + ".partial").writeText("1") },
        )
        for ((n, left) in steps.withIndex()) {
            aside.deleteRecursively()
            assertTrue(current.deleteRecursively() && current.mkdirs())
            made.writeText(note)
            left()

            start().course("과목")
            assertEquals("died after step $n", 1, phone!!.store.damaged().size)
            assertEquals("died after step $n", 1, start().items.items().size)
            assertEquals("died after step $n", 1, phone!!.store.damaged().size)

            phone!!.close()
            assertTrue(File(current, "owner.db").delete())
            start().owner.identity()
            assertEquals("the next loss, after step $n", 2, phone!!.store.damaged().size)
            phone!!.close()
        }
    }

    /** The platform's WAL syncs no commit, and what the note says must be on disk before the note is. */
    @Test
    fun `the transaction that makes the tables is synced as every other is`() {
        val said = mutableListOf<List<String?>>()
        val asked = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                for (pragma in listOf("synchronous", "journal_mode")) said += db.query("PRAGMA $pragma").use(Cursor::rows)
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val store = StoreFolder(File(folder.root, "young"), aside, File(folder.root, AppGraph.REPLACED_STORES), Clock.systemUTC()).also { it.database.parentFile!!.mkdirs() }
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(ApplicationProvider.getApplicationContext()).name(store.database.path).callback(asked).build()

        store.openHelperFactory().create(configuration).use { helper ->
            helper.setWriteAheadLoggingEnabled(true)
            helper.writableDatabase
        }

        assertEquals("FULL, in WAL", listOf(listOf("2"), listOf("wal")), said)
    }

    /** Were a row written without it, the loss of the database would later pass for a first start. */
    @Test
    fun `a database that cannot be noted as made does not open`() {
        val inTheWay = File(made.path + ".partial").apply { mkdirs() }

        assertThrows(IOException::class.java) { start().owner.identity() }

        assertTrue(inTheWay.delete())
        start().owner.identity()
        assertEquals(emptyList<StoreFolder.Damaged>(), phone!!.store.damaged())
    }

    /** The process dies between the folder being put aside and a new one being made. */
    @Test
    fun `a start without the folder makes the database, and the originals there are kept`() {
        val first = start()
        first.owner.identity()
        first.close()
        val original = File(File(folder.root, AppGraph.BLOBS).apply { mkdirs() }, "ab".repeat(32)).apply { writeText("원본") }
        assertTrue(aside.mkdirs() && current.renameTo(File(aside, "1")))

        val next = start()
        next.owner.look()

        assertTrue(original.exists())
        assertEquals(1, next.store.damaged().size)
    }

    private companion object {
        const val PAGE = 4096
    }
}
