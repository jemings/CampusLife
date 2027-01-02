package campuslife.android

import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import campuslife.android.agenda.AgendaList
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.campus.Campus
import campuslife.android.data.CachedRow
import campuslife.android.data.Captures
import campuslife.android.data.DeletingProvider
import campuslife.android.data.EntityRef
import campuslife.android.data.Excerpt
import campuslife.android.data.Excerpts
import campuslife.android.data.MaterialFiles
import campuslife.android.data.NoteDraft
import campuslife.android.data.NoteText
import campuslife.android.data.Notes
import campuslife.android.data.inTransaction
import campuslife.android.record.AndroidRecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.android.ui.CampusModel
import campuslife.android.ui.CourseDraft
import campuslife.android.ui.LecturesModel
import campuslife.android.ui.MaterialsModel
import campuslife.android.ui.QuickNoteModel
import campuslife.android.ui.SlotDraft
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.DateValue
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Progress
import campuslife.wire.Rating
import campuslife.wire.TaskFields
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/** The app's own wiring: what each write leads to and what the upkeep does, over the graph the app makes. */
@RunWith(AndroidJUnit4::class)
class AppGraphTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val alarmManager = app.getSystemService(AlarmManager::class.java)
    private lateinit var graph: AppGraph

    @Before
    fun open() {
        awaitUpkeep()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        graph = AppGraph(app)
    }

    @Test
    fun `a course saved on the screen plans its alarms`() {
        graph.campus.edit(CampusModel.Editing.Course(null, everyDay()))
        graph.campus.save()

        waitFor { classAlarms() > 0 }
    }

    /** #117 decision 1, as the app wires it: a check goes through the write seam, whose hook plans again at once. */
    @Test
    fun `checking an item off takes its reminders off the alarms at once, and unchecking it sets them again`() {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val reminder = now.plus(Duration.ofHours(2))
        val fields = TaskFields(Progress.PLANNED, reminders = listOf(reminder)).toJson()
        val id = offMain {
            graph.items.create(ItemData(kind = ItemKind.TASK, title = "보고서", dueAt = DateValue.At(now.plus(Duration.ofDays(1))), fields = fields))
        }
        waitFor { reminderAlarms(id) == 1 }

        graph.agenda.check(agendaRow(id) { !it.checked })
        waitFor { reminderAlarms(id) == 0 }

        graph.agenda.uncheck(agendaRow(id) { it.checked })
        waitFor { reminderAlarms(id) == 1 }
        assertEquals(listOf(reminder), (offMain { graph.items.items() }.single { it.id == id }.typedFields() as TaskFields).reminders)
    }

    /**
     * #117 PR2 review: a clock, date or zone the user sets turns the 할 일 list's day at once, though the midnight timer
     * still waits for the day it counted from.
     */
    @Test
    fun `a clock, date or zone set on the device turns the 할 일 list's day at once`() {
        for (action in listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) {
            // Wednesday 2026-03-04 10:00 in Seoul; the Item is due at 23:00 that day.
            var now = Instant.parse("2026-03-04T01:00:00Z")
            val clock = object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId): Clock = this

                override fun instant(): Instant = now
            }
            graph = AppGraph(app, clock = clock)
            val id = offMain {
                graph.items.create(ItemData(kind = ItemKind.TASK, title = action, dueAt = DateValue.At(Instant.parse("2026-03-04T14:00:00Z")), fields = TaskFields(Progress.PLANNED).toJson()))
            }
            agendaRow(id) { true }
            assertEquals(AgendaList.Bucket.TODAY, bucketOf(id))

            now = Instant.parse("2026-03-05T01:00:00Z")
            app.sendBroadcast(Intent(action))
            shadowOf(Looper.getMainLooper()).idle()

            val turned = runBlocking {
                withTimeoutOrNull(10_000) { graph.agenda.list.filterNotNull().first { bucketOf(it, id) == AgendaList.Bucket.PAST } }
            }
            assertTrue("$action turned no day", turned != null)
        }
    }

    private fun bucketOf(id: String): AgendaList.Bucket? = bucketOf(graph.agenda.list.value!!, id)

    private fun bucketOf(list: AgendaList, id: String): AgendaList.Bucket? =
        list.buckets.entries.singleOrNull { (_, rows) -> rows.any { it.itemId == id } }?.key

    @Test
    fun `a note is kept as it is typed, and is in the captures at once`() {
        graph.quickNote.open()
        graph.quickNote.type("내일 휴강")
        graph.quickNote.save()

        waitFor { graph.quickNote.state.value.kept != null }

        assertEquals(QuickNoteModel.State(kept = true), graph.quickNote.state.value)
        assertEquals(1, listed().size)
    }

    @Test
    fun `a card rated has its rating, and is done for today`() {
        offMain { graph.items.create(ItemData(kind = ItemKind.FLASHCARD, title = "스택은?", body = "나중에 넣은 것이 먼저 나옵니다.", fields = JsonObject(emptyMap()))) }
        val card = runBlocking { withTimeout(10_000) { graph.cards.deck.first { it?.due?.size == 1 } } }!!.due.single().id

        graph.cards.start(null, every = false)
        graph.cards.reveal(card)
        graph.cards.rate(card, Rating.GOOD)

        waitFor { graph.cards.state.value.round?.rated == 1 }
        assertEquals(1, offMain { graph.db.cache().rowsOf("recall") }.size)
        waitFor { runBlocking { graph.cards.deck.first() }?.due?.isEmpty() == true }
    }

    /** What a process that died while a capture came in left, a copy and a part. */
    @Test
    fun `the upkeep drops the abandoned parts and no original, and the settings say how many no row names`() {
        val named = offMain { photographed("칠판") }
        val unnamed = "ab".repeat(32)
        blob(unnamed).writeText("사본")
        blob("incoming-123.part").writeText("사")

        assertTrue(offMain { graph.upkeep.run() })

        assertEquals(setOf(named, unnamed), blob(".").list().orEmpty().toSet())
        graph.settingsModel.load()
        waitFor { graph.settingsModel.state.value.unnamed == 1 }
    }

    /** The platform deletes the files of a database it finds damaged, and they may be all there is of the user's data. */
    @Test
    fun `a damaged database is put aside whole and told of, and the app goes on with the originals kept`() {
        val original = offMain { photographed("칠판") }
        val damaged = damage()

        assertTrue(offMain { graph.upkeep.run() })

        assertEquals("the database was not made anew", emptyList<Captures.Listed>(), listed())
        assertTrue("the only copy of the original is gone", blob(original).isFile)
        val aside = File(app.filesDir, AppGraph.DAMAGED_STORES).listFiles().orEmpty().single()
        assertTrue("what was damaged is not kept as it was", File(aside, "owner.db").readBytes().contentEquals(damaged))
        graph.settingsModel.load()
        waitFor { graph.settingsModel.state.value.news.isNotEmpty() }

        offMain { photographed("새 칠판") }
        assertTrue(offMain { graph.upkeep.run() })
        assertTrue("the original went once a capture was made", blob(original).isFile)

        graph.settingsModel.dismissDamaged()
        waitFor { graph.settingsModel.state.value.news.isEmpty() }
        graph = AppGraph(app)
        graph.settingsModel.load()
        waitFor { graph.settingsModel.state.value.damaged.size == 1 }
        assertTrue("the user is told again of what they read", graph.settingsModel.state.value.news.isEmpty())
    }

    /** The process was killed: nothing but the draft was written of the note. */
    @Test
    fun `what was typed on a note as the process was killed is a note once the app starts`() {
        val id = UUID.randomUUID().toString()
        offMain { Notes(graph.owner, File(app.filesDir, AppGraph.NOTE_DRAFTS)).keep(NoteDraft(id, NoteText("", "힙의 조건"), began = null)) }

        graph = AppGraph(app)
        offMain { graph.upkeep.run() }

        waitFor { offMain { graph.items.items() }.map { it.id to it.title } == listOf(id to "힙의 조건") }
        waitFor { File(app.filesDir, AppGraph.NOTE_DRAFTS).list().orEmpty().isEmpty() }
    }

    @Test
    fun `what waits on a note goes as the trash is emptied of it`() {
        val id = offMain { graph.items.create(ItemData(ItemKind.NOTE, "힙", body = "처음", fields = JsonObject(emptyMap()))) }
        graph.notes.open(id)
        waitFor { graph.notes.open.value != null }
        graph.notes.open.value!!.body.edit { append(" 더 적은 글") }
        offMain { graph.items.delete(EntityRef(MutableEntity.ITEM, id)) }
        graph.notes.close()
        waitFor { id in graph.notes.waiting.value }

        graph.trash.deleteForGood(setOf(id))

        waitFor { graph.notes.waiting.value.isEmpty() }
        assertEquals(emptyList<String>(), File(app.filesDir, AppGraph.NOTE_DRAFTS).list().orEmpty().toList())
    }

    /** #215: the recording's Capture went with the database, and its folder may hold the only copy of its sound. */
    @Test
    fun `a dead recording outlives a damaged database`() {
        val folder = File(app.filesDir, AppGraph.RECORDINGS)
        val lost = offMain {
            val campus = Campus(graph.items)
            val dying = Recordings(folder, campus, graph.captures, { OneSegment("강의") }, AndroidRecordingClock(app))
            dying.start(campus.addCourse("자료구조", CourseFields()))
        }
        damage()

        assertTrue(offMain { graph.upkeep.run() })

        val revived = listed().single()
        assertNotEquals("the database was not made anew", lost, revived.id)
        assertFalse(revived.open)
        assertEquals(1, offMain { graph.db.cache().rowsOf("attachment") }.size)
        assertFalse(File(folder, lost).exists())
    }

    /** #209: in WAL the platform's own setting syncs no commit, so a power cut may take the rows and leave the originals. */
    @Test
    fun `the connection writes use syncs every commit, after a transaction and a reopen too`() {
        val full = "wal" to 2
        assertEquals(full, offMain { writingMode() })

        val made = offMain { graph.owner.identity() }
        assertEquals(full, offMain { writingMode() })

        offMain { graph.db.close() }
        graph = AppGraph(app)
        assertEquals(made, offMain { graph.owner.identity() })
        assertEquals(full, offMain { writingMode() })
    }

    /** The journal and synchronous modes of the connection a write transaction holds. */
    private fun writingMode(): Pair<String, Int> = graph.db.inTransaction {
        val database = graph.db.openHelper.writableDatabase
        val journal = database.query("PRAGMA journal_mode").use { rows -> rows.moveToFirst().let { rows.getString(0) } }
        val synchronous = database.query("PRAGMA synchronous").use { rows -> rows.moveToFirst().let { rows.getInt(0) } }
        journal to synchronous
    }

    /** The app before its first start, as the application under test made a database already. */
    private fun asNew() {
        offMain { app.graph.db.close() }
        assertTrue(File(app.filesDir, AppGraph.STORE).deleteRecursively())
    }

    /** The app's next process, whose database file was damaged since; returns what the file holds. */
    private fun damage(): ByteArray {
        offMain { graph.db.close() }
        val database = File(app.filesDir, "${AppGraph.STORE}/owner.db")
        assertTrue("the database is not where the test damages it", database.isFile)
        for (suffix in listOf("-wal", "-shm")) File(database.path + suffix).delete()
        val bytes = ByteArray(8192) { 'x'.code.toByte() }
        database.writeBytes(bytes)
        graph = AppGraph(app)
        return bytes
    }

    /** A Capture of one photo; returns the sha256 of its original. */
    private fun photographed(content: String): String {
        val photo = Captures.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY)
        graph.captures.capture(Origin(OriginType.CAMERA), listOf(Captures.Incoming({ content.byteInputStream() }, photo)))
        return digest(content.toByteArray())
    }

    private fun listed(): List<Captures.Listed> = runBlocking { withTimeout(10_000) { graph.captures.observeRecent().first() } }

    private fun blob(name: String) = File(File(app.filesDir, AppGraph.BLOBS), name)

    /** A course meeting at noon every day of the coming week in the display zone. */
    private fun everyDay(): CourseDraft {
        val today = LocalDate.now(ZoneId.of("Asia/Seoul"))
        return CourseDraft(title = "자료구조", slots = listOf(SlotDraft((1..7).toSet(), "12:00", "13:00", today.toString(), today.plusDays(7).toString())))
    }

    @Test
    fun `an export writes the original through the app's document writer`() {
        val bytes = "3주차 과제".toByteArray()
        val sha = digest(bytes)
        offMain { graph.db.cache().put(fileRow(EXPORTED, sha)) }
        File(File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }, sha).writeBytes(bytes)
        val target = Uri.parse("content://campuslife.test.graph/documents/written")
        val written = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(target, written)

        graph.stock.evidence.chosen(EXPORTED, target)

        waitFor { written.toByteArray().contentEquals(bytes) }
    }

    @Test
    fun `an export whose original is not here deletes the document through the app's document writer`() {
        DeletingProvider.asked.clear()
        Robolectric.setupContentProvider(DeletingProvider::class.java, "campuslife.test.graph")
        offMain { graph.db.cache().put(fileRow(EXPORTED, "cd".repeat(32))) }

        graph.stock.evidence.chosen(EXPORTED, Uri.parse("content://campuslife.test.graph/documents/empty"))

        waitFor { "android:deleteDocument" in DeletingProvider.asked }
    }

    /** The materials the app gives "강의" are its own: cut from them, it would open nothing. */
    @Test
    fun `a lecture's note is read through the app's materials, and a file that is not here is said not to be`() {
        offMain { LectureRows.put(app, graph) }
        val lectures = graph.lectures
        runBlocking {
            withTimeout(10_000) {
                val page = launch(start = CoroutineStart.UNDISPATCHED) { lectures.detail.collect {} }
                lectures.open(lectures.list.filterNotNull().first { it.courses.isNotEmpty() }.courses.single().lectures.single())
                lectures.note.first { it?.step is LecturesModel.Text.Shown }
                lectures.view(lectures.detail.filterNotNull().first { it.files.isNotEmpty() }.files.single())
                assertEquals(MaterialsModel.Step.Unavailable(MaterialFiles.Reason.NOT_HERE), lectures.material.first { it?.step is MaterialsModel.Step.Unavailable }?.step)
                page.cancel()
            }
        }
    }

    /** What is open of a file the user purged closes with it. */
    @Test
    fun `a page open is closed once its file is purged`() {
        val file = Captures.NewFile(AttachmentRole.FILE, CloudPolicy.LOCAL_ONLY, filename = "과제.pdf")
        val sha = digest("%PDF-1.7 과제".toByteArray())
        offMain { graph.captures.capture(Origin(OriginType.IMPORT), listOf(Captures.Incoming({ "%PDF-1.7 과제".byteInputStream() }, file))) }
        graph.citations.cite(Locator.PdfPage(1, sha, 1))
        val open = graph.citations.evidence.material
        waitFor { open.value?.step is MaterialsModel.Step.Showing }

        offMain { graph.owner.purge(setOf(sha)) }

        waitFor { open.value?.step !is MaterialsModel.Step.Showing }
        assertFalse(blob(sha).exists())
    }

    @Test
    fun `an Inbox excerpt reads the snapshot's extraction body through the app's materials`() {
        val page = "<p>신청은 3월 16일까지입니다.</p>".toByteArray()
        val snapshot = digest(page)
        val body = """{"blob":"$snapshot","blocks":[{"block_type":"paragraph","id":"${"ab".repeat(32)}","refs":[{"block_index":0,""" +
            """"blob":"$snapshot","heading_path":[],"kind":"doc_path","v":1}],"text":"신청은 3월 16일까지입니다."}],""" +
            """"extractor":{"id":"html","params":{},"version":"1"},"v":1}"""
        val sha = digest(body.toByteArray())
        File(File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }, sha).writeBytes(body.toByteArray())

        val ask = Excerpts.Ask(snapshot, Excerpts.Extraction("00000000-0000-4000-8000-000000000041", sha), null)

        val excerpt = runBlocking { withTimeout(10_000) { graph.excerpts.of(ask).last() } }

        assertEquals(Excerpt.Shown("신청은 3월 16일까지입니다.", cut = false), excerpt)
    }

    @Test
    fun `a cited page saves through the app's document writer`() {
        val bytes = "%PDF-1.7 렌디션".toByteArray()
        val sha = digest(bytes)
        File(File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }, sha).writeBytes(bytes)
        val target = Uri.parse("content://campuslife.test.graph/documents/cited")
        val written = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(target, written)

        graph.citations.evidence.chosen(MaterialsModel.Subject.Cited(sha, null).key, target)

        waitFor { written.toByteArray().contentEquals(bytes) }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fileRow(id: String, sha: String) = CachedRow(
        "attachment",
        id,
        1,
        """{"id": "$id", "capture_id": "00000000-0000-4000-8000-000000000011", "blob_sha256": "$sha", "role": "file",
           "cloud_policy": "local_only", "detected_mime": "text/plain", "original_filename": "과제.txt"}""",
    )

    /** The moments of [itemId]'s reminders set as alarms. */
    private fun reminderAlarms(itemId: String): Int = shadowOf(alarmManager).scheduledAlarms
        .mapNotNull { shadowOf(it.operation).savedIntent.data?.schemeSpecificPart }
        .filter { it.startsWith("reminder:$itemId:") }
        .toSet().size

    private fun agendaRow(itemId: String, condition: (AgendaList.Row) -> Boolean): AgendaList.Row =
        runBlocking { withTimeout(10_000) { graph.agenda.list.filterNotNull().first { list -> list.rows.any { it.itemId == itemId && condition(it) } } } }
            .rows.first { it.itemId == itemId && condition(it) }

    private fun classAlarms(): Int = shadowOf(alarmManager).scheduledAlarms
        .map { shadowOf(it.operation).savedIntent }
        .count { it.action == AlarmScheduler.ACTION_FIRE }

    /** Runs [block] on a thread of its own, as the app's writes and passes run: Room refuses the main thread. */
    private fun <T> offMain(block: () -> T): T {
        var result: Result<T>? = null
        thread { result = runCatching(block) }.join()
        return result!!.getOrThrow()
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < until)
            Thread.sleep(20)
        }
    }

    /** Writes [sound] into its first segment and goes on, as until its process dies. */
    private class OneSegment(private val sound: String) : SegmentRecorder {
        override fun start(first: File, next: () -> File, listener: SegmentRecorder.Listener) {
            first.writeText(sound)
            listener.onSegmentOpened(first)
        }

        override fun pause() = Unit

        override fun resume() = Unit

        override fun stop() = Unit
    }

    private companion object {
        const val EXPORTED = "00000000-0000-4000-8000-000000000051"
    }
}
