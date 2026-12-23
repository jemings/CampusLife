package campuslife.android

import android.app.AlarmManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import campuslife.android.agenda.AgendaList
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.alarm.ClassAlarms
import campuslife.android.campus.Campus
import campuslife.android.data.BlobEvent
import campuslife.android.data.CachedRow
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.DeletingProvider
import campuslife.android.data.Excerpt
import campuslife.android.data.Excerpts
import campuslife.android.data.FeedRead
import campuslife.android.data.inTransaction
import campuslife.android.link.GcmSealer
import campuslife.android.link.PairingVault
import campuslife.android.record.AndroidRecordingClock
import campuslife.android.record.Recordings
import campuslife.android.record.SegmentRecorder
import campuslife.android.sync.FakeHub
import campuslife.android.sync.LARGE_BLOB_BYTES
import campuslife.android.sync.MaterialFiles
import campuslife.android.sync.SyncOutcome
import campuslife.android.sync.SyncScheduler
import campuslife.android.ui.CampusModel
import campuslife.android.ui.CourseDraft
import campuslife.android.ui.LecturesModel
import campuslife.android.ui.MaterialsModel
import campuslife.android.ui.QuickNoteModel
import campuslife.android.ui.SlotDraft
import campuslife.wire.AttachmentRole
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.ChangesPage
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.DateValue
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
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
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.TimeZone
import javax.crypto.KeyGenerator
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

/** The app's own wiring: what each write and each pass leads to, over the graph the app makes. */
@RunWith(AndroidJUnit4::class)
class AppGraphTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val alarmManager = app.getSystemService(AlarmManager::class.java)
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var graph: AppGraph

    @Before
    fun open() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        graph = AppGraph(app) { key }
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
            graph = AppGraph(app, clock = clock) { key }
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
    fun `the Inbox reads its times in Seoul whatever zone the device is set to`() {
        val zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            val suggestion = """{"id":"00000000-0000-4000-8000-000000000001","source_artifact_id":"00000000-0000-4000-8000-0000000000a1",
                "action":"create_item","proposed":{"kind":"assignment","title":"과제 2","due_at":"2026-03-16T14:59:00.000Z","fields":{}},
                "evidence":[],"fingerprint":"${"0".repeat(64)}","state":"open"}"""
            offMain { graph.db.cache().put(CachedRow("suggestion", "00000000-0000-4000-8000-000000000001", 1, suggestion)) }

            val shown = runBlocking { withTimeout(10_000) { graph.inbox.shown.filterNotNull().first { it.cards.isNotEmpty() } } }

            assertEquals(CellValue.When(LocalDate.of(2026, 3, 16), LocalTime.of(23, 59)), shown.cards.single().form!!.proposed(Cell.DUE_AT))
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun `a write with a link starts the passes again`() {
        linked("https://hub.example.invalid/")

        offMain { graph.items.create(ItemData(kind = ItemKind.COURSE, title = "자료구조", fields = JsonObject(emptyMap()))) }

        val work = WorkManager.getInstance(app)
        assertEquals(1, work.getWorkInfosForUniqueWork(SyncScheduler.PERIODIC).get().size)
        assertEquals(1, work.getWorkInfosForUniqueWork(SyncScheduler.SYNC).get().size)
    }

    @Test
    fun `a card rated with a link starts the passes again`() {
        linked("https://hub.example.invalid/")
        offMain { graph.db.cache().put(HubRows.flashcard(1, "스택은?")) }
        runBlocking { withTimeout(10_000) { graph.cards.deck.first { it?.due?.size == 1 } } }

        graph.cards.start(null, every = false)
        graph.cards.reveal(HubRows.id(1))
        graph.cards.rate(HubRows.id(1), Rating.GOOD)
        waitFor { graph.cards.state.value.round?.rated == 1 }

        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork(SyncScheduler.SYNC).get().size)
        assertEquals(1, offMain { graph.db.outbox().inState("pending") }.size)
    }

    @Test
    fun `a capture sealed with a link starts the passes again`() {
        linked("https://hub.example.invalid/")

        offMain {
            val id = graph.captures.open(Origin(OriginType.CAMERA))
            graph.captures.addFile(id, "칠판".byteInputStream(), CaptureOutbox.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))
            WorkManager.getInstance(app).cancelAllWork().result.get()
            graph.captures.seal(id)
        }

        val work = WorkManager.getInstance(app)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), work.getWorkInfosForUniqueWork(SyncScheduler.PERIODIC).get().map { it.state })
        assertEquals(listOf(WorkInfo.State.ENQUEUED), work.getWorkInfosForUniqueWork(SyncScheduler.SYNC).get().map { it.state })
    }

    /** WorkManager without its table: it answers no question about its work. */
    @Test
    fun `a note stored while WorkManager fails is kept once, and an Item written then has its alarm`() {
        linked("https://hub.example.invalid/")
        (WorkManager.getInstance(app) as WorkManagerImpl).workDatabase.openHelper.writableDatabase.execSQL("DROP TABLE WorkName")

        graph.quickNote.open()
        graph.quickNote.type("내일 휴강")
        graph.quickNote.save()
        waitFor { graph.quickNote.state.value.kept != null }
        assertEquals(QuickNoteModel.State(kept = true), graph.quickNote.state.value)
        assertEquals(1, offMain { graph.captures.views() }.size)

        val reminder = Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(Duration.ofHours(2))
        val fields = TaskFields(Progress.PLANNED, reminders = listOf(reminder)).toJson()
        val id = offMain { graph.items.create(ItemData(kind = ItemKind.TASK, title = "보고서", fields = fields)) }
        waitFor { reminderAlarms(id) == 1 }
    }

    @Test
    fun `the end of a pass plans the alarms again, whatever its outcome`() {
        linked("https://127.0.0.1:9/")
        graph.campus.edit(CampusModel.Editing.Course(null, everyDay()))
        graph.campus.save()
        waitFor { classAlarms() > 0 }
        graph.alarmSettings.setClassAlarms(ClassAlarms(enabled = false))

        assertEquals(SyncOutcome.HubNotReached, offMain { graph.sync.run(false) })

        assertEquals(0, classAlarms())
    }

    @Test
    fun `the end of a pass drops the originals the Hub holds and backed up long enough ago, whatever its outcome`() {
        linked("https://127.0.0.1:9/")
        val sha256 = offMain {
            graph.store.knowHub(HUB_ID, EPOCH)
            val id = graph.captures.open(Origin(OriginType.CAMERA))
            graph.captures.addFile(id, "칠판".byteInputStream(), CaptureOutbox.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))
            graph.captures.seal(id)
            val attachment = graph.db.captures().attachments(id).single()
            graph.store.onUpload(attachment.sha256, BlobEvent.SESSION_OPENED)
            graph.store.onUpload(attachment.sha256, BlobEvent.HUB_HAS_BLOB)
            val commit = graph.db.outbox().overlayOf("capture", id).single().mutationId
            graph.store.onResults(listOf(MutationResult(commit, MutationOutcome.APPLIED)))
            graph.store.beginPull()
            graph.store.applyPage(ChangesPage(HUB_ID, EPOCH, emptyList(), nextSince = 1, hasMore = false))
            val backup = Instant.now().minus(Duration.ofDays(30))
            graph.db.cache().put(CachedRow("attachment", attachment.id, 1, """{"id":"${attachment.id}","backed_up_at":"$backup"}"""))
            attachment.sha256
        }

        assertEquals(SyncOutcome.HubNotReached, offMain { graph.sync.run(false) })

        assertNull(offMain { graph.db.blobs().get(sha256) })
        assertEquals(emptyList<CaptureOutbox.CaptureView>(), offMain { graph.captures.views() })
    }

    /** #209: what a process that died while a capture came in left, a copy and a part. */
    @Test
    fun `the end of a pass drops the copies no row names and the abandoned parts, whatever its outcome`() {
        linked("https://127.0.0.1:9/")
        val blobs = File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }
        val named = offMain {
            val id = graph.captures.open(Origin(OriginType.CAMERA))
            graph.captures.addFile(id, "칠판".byteInputStream(), CaptureOutbox.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))
            graph.db.captures().blobsOf(id).single()
        }
        File(blobs, "ab".repeat(32)).writeText("사본")
        File(blobs, "incoming-123.part").writeText("사")

        assertEquals(SyncOutcome.HubNotReached, offMain { graph.sync.run(false) })

        assertEquals(listOf(named), blobs.list().orEmpty().toList())
    }

    /** #209: a corrupt database is deleted and made anew by the platform; the originals it named may be on no Hub. */
    @Test
    fun `originals outlive a database that was corrupt and made anew, and the captures made since`() {
        linked("https://127.0.0.1:9/")
        val original = offMain { photographed("칠판") }
        openAgainWithCorruptDatabase()

        assertEquals(SyncOutcome.HubNotReached, offMain { graph.sync.run(false) })

        assertEquals("the database was not made anew", emptyList<CaptureOutbox.CaptureView>(), offMain { graph.captures.views() })
        assertTrue("the only copy of the original is gone", blob(original).isFile)

        offMain { photographed("새 칠판") }
        assertEquals(SyncOutcome.HubNotReached, offMain { graph.sync.run(false) })

        assertTrue("the original went once a capture was made", blob(original).isFile)
    }

    /** #215: the recording's Capture went with the database, and its folder may hold the only copy of its sound. */
    @Test
    fun `a dead recording outlives a database that was corrupt and made anew`() {
        val folder = File(app.filesDir, AppGraph.RECORDINGS)
        val lost = offMain {
            val campus = Campus(graph.items)
            val dying = Recordings(folder, campus, graph.captures, { OneSegment("강의") }, AndroidRecordingClock(app))
            dying.start(campus.addCourse("자료구조", CourseFields()))
        }
        openAgainWithCorruptDatabase()

        offMain { graph.recordings.recover() }

        val revived = offMain { graph.captures.views() }.single()
        assertNotEquals("the database was not made anew", lost, revived.id)
        assertTrue(revived.sealed)
        assertEquals(1, revived.attachments)
        assertFalse(File(folder, lost).exists())
    }

    /** #209: a first share makes the database; its copies have rows, so they are none a lost database left. */
    @Test
    fun `the copies of the capture that first opens the store are not listed as kept`() {
        val file = CaptureOutbox.NewFile(AttachmentRole.FILE, CloudPolicy.LOCAL_ONLY)

        offMain { graph.captures.capture(Origin(OriginType.SHARE), listOf(CaptureOutbox.Incoming({ "공유".byteInputStream() }, file))) }

        assertFalse("the copies of a first capture are kept for good", blob(KEPT_UNNAMED).exists())
    }

    @Test
    fun `no copy goes while the list of those kept cannot be read, and the abandoned parts do`() {
        linked("https://127.0.0.1:9/")
        offMain { graph.captures.views() }
        val unnamed = "ab".repeat(32)
        File(app.filesDir, AppGraph.BLOBS).mkdirs()
        blob(unnamed).writeText("사본")
        blob("incoming-123.part").writeText("사")
        blob(KEPT_UNNAMED).writeText("no list")

        assertEquals(SyncOutcome.HubNotReached, offMain { graph.sync.run(false) })

        assertTrue("a copy went", blob(unnamed).isFile)
        assertFalse("the abandoned part stayed", blob("incoming-123.part").exists())
    }

    @Test
    fun `a database made anew does not open while the copies there cannot be listed as kept`() {
        val unnamed = "ab".repeat(32)
        assertTrue(File(blob(KEPT_UNNAMED), "in the way").mkdirs())
        blob(unnamed).writeText("사본")

        assertThrows(IOException::class.java) { offMain { graph.captures.views() } }

        assertTrue(blob(KEPT_UNNAMED).deleteRecursively())
        assertEquals(emptyList<CaptureOutbox.CaptureView>(), offMain { graph.captures.views() })
        assertEquals(setOf(unnamed, KEPT_UNNAMED), blob(".").list().orEmpty().toSet())
    }

    /** #209: in WAL the platform's own setting syncs no commit, so a power cut may take the rows and leave the originals. */
    @Test
    fun `the connection writes use syncs every commit, after a transaction and a reopen too`() {
        val full = "wal" to 2
        assertEquals(full, offMain { writingMode() })

        offMain { graph.store.knowHub(HUB_ID, EPOCH) }
        assertEquals(full, offMain { writingMode() })

        offMain { graph.db.close() }
        graph = AppGraph(app) { key }
        assertEquals(HUB_ID, offMain { graph.store.standing() }?.hubId)
        assertEquals(full, offMain { writingMode() })
    }

    /** The journal and synchronous modes of the connection a write transaction holds. */
    private fun writingMode(): Pair<String, Int> = graph.db.inTransaction {
        val database = graph.db.openHelper.writableDatabase
        val journal = database.query("PRAGMA journal_mode").use { rows -> rows.moveToFirst().let { rows.getString(0) } }
        val synchronous = database.query("PRAGMA synchronous").use { rows -> rows.moveToFirst().let { rows.getInt(0) } }
        journal to synchronous
    }

    /** The app's next process, whose database file was corrupted since. */
    private fun openAgainWithCorruptDatabase() {
        offMain { graph.db.close() }
        val database = app.getDatabasePath(AppGraph.DATABASE)
        for (suffix in listOf("-wal", "-shm", "-journal")) File(database.path + suffix).delete()
        database.writeBytes(ByteArray(8192) { 'x'.code.toByte() })
        graph = AppGraph(app) { key }
    }

    /** An open Capture of one photo; returns the sha256 of its copy. */
    private fun photographed(content: String): String {
        val id = graph.captures.open(Origin(OriginType.CAMERA))
        graph.captures.addFile(id, content.byteInputStream(), CaptureOutbox.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))
        return graph.db.captures().blobsOf(id).single()
    }

    private fun blob(name: String) = File(File(app.filesDir, AppGraph.BLOBS), name)

    /** A course meeting at noon every day of the coming week in the display zone. */
    private fun everyDay(): CourseDraft {
        val today = LocalDate.now(ZoneId.of("Asia/Seoul"))
        return CourseDraft(title = "자료구조", slots = listOf(SlotDraft((1..7).toSet(), "12:00", "13:00", today.toString(), today.plusDays(7).toString())))
    }

    @Test
    fun `a large material over a metered network waits for the user's yes, as the app wires it`() {
        val hub = FakeHub(hubId = HUB_ID)
        hub.once({ it.path == "/v1/blobs/$LARGE" }) { request ->
            hub.blobBytes(request, 200, ByteArray(0), null).newBuilder().body(Unread(LARGE_BLOB_BYTES + 1)).build()
        }
        graph = AppGraph(app, http = { OkHttpClient.Builder().addInterceptor(hub).build() }) { key }
        linked("https://hub.example.invalid/")
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        connectivity.activeNetwork?.let { network ->
            val metered = ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
            shadowOf(connectivity).setNetworkCapabilities(network, metered)
        }

        val opened = runBlocking { withTimeout(10_000) { graph.materials.open(LARGE).last() } }

        assertEquals(MaterialFiles.Opened.Large(LARGE_BLOB_BYTES + 1), opened)
    }

    /** Cut from either, a phone that only syncs or only opens material would not tell its clock is ahead (D41). */
    @Test
    fun `a pass tells the Hub's clock to the reviews, as the app wires it`() = tellsTheClock { graph.sync.run(false) }

    @Test
    fun `a material fetched tells the Hub's clock to the reviews, as the app wires it`() = tellsTheClock {
        runBlocking { withTimeout(10_000) { graph.materials.open(LARGE).last() } }
    }

    private fun tellsTheClock(asks: () -> Unit) {
        val hub = FakeHub(hubId = HUB_ID).apply { date = "Wed, 04 Mar 2026 01:00:00 GMT" }
        graph = AppGraph(app, http = { OkHttpClient.Builder().addInterceptor(hub).build() }) { key }
        linked("https://hub.example.invalid/")
        assertNull(graph.hubClock.heard.value)

        offMain(asks)

        assertEquals(Instant.parse("2026-03-04T01:00:00Z"), graph.hubClock.heard.value?.at)
    }

    @Test
    fun `clearing downloaded material in settings empties the app's copies`() {
        val copy = File(File(app.filesDir, AppGraph.HUB_COPIES).apply { mkdirs() }, LARGE).apply { writeText("사본") }

        graph.settingsModel.clearDownloaded()

        waitFor { !copy.exists() }
    }

    @Test
    fun `an export writes the original through the app's document writer`() {
        val bytes = "3주차 과제".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        File(File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }, sha).writeBytes(bytes)
        offMain { graph.db.cache().put(fileRow(EXPORTED, sha)) }
        val target = Uri.parse("content://campuslife.test.graph/documents/written")
        val written = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(target, written)

        graph.materialsModel.chosen(EXPORTED, target)

        waitFor { written.toByteArray().contentEquals(bytes) }
    }

    @Test
    fun `an export that cannot fetch its original deletes the document through the app's document writer`() {
        DeletingProvider.asked.clear()
        Robolectric.setupContentProvider(DeletingProvider::class.java, "campuslife.test.graph")
        offMain { graph.db.cache().put(fileRow(EXPORTED, "cd".repeat(32))) }

        graph.materialsModel.chosen(EXPORTED, Uri.parse("content://campuslife.test.graph/documents/empty"))

        waitFor { "android:deleteDocument" in DeletingProvider.asked }
    }

    /** The feed and the materials the app gives "강의" are its own: cut from either, it would say what is not so, or open nothing. */
    @Test
    fun `a lecture's note is read through the app's materials, and its page tells how much of the feed is here`() {
        offMain { LectureRows.put(app, graph) }
        val lectures = graph.lectures
        val reads = mutableListOf<FeedRead>()
        runBlocking {
            withTimeout(10_000) {
                val page = launch(start = CoroutineStart.UNDISPATCHED) { lectures.detail.filterNotNull().collect { reads += it.read } }
                lectures.open(lectures.list.filterNotNull().first { it.courses.isNotEmpty() }.courses.single().lectures.single())
                lectures.note.first { it?.step is LecturesModel.Text.Shown }
                lectures.view(lectures.detail.filterNotNull().first { it.files.isNotEmpty() }.files.single())
                assertEquals(MaterialsModel.Step.Unavailable(MaterialFiles.Reason.NOT_PAIRED), lectures.material.first { it?.step is MaterialsModel.Step.Unavailable }?.step)
                // What was awaited may all have been there: the collector then had no turn yet on this one thread.
                while (reads.isEmpty()) delay(10)
                page.cancel()
            }
        }
        assertEquals(setOf(FeedRead.UNKNOWN), reads.toSet())
    }

    /** The other Hub has other lectures: none of the one before stays open, nor is called gone. */
    @Test
    fun `moving to another Hub closes the lecture open, with its note`() {
        offMain { LectureRows.put(app, graph) }
        val lectures = graph.lectures
        runBlocking {
            withTimeout(10_000) {
                val page = launch(start = CoroutineStart.UNDISPATCHED) { lectures.detail.collect {} }
                lectures.open(lectures.list.filterNotNull().first { it.courses.isNotEmpty() }.courses.single().lectures.single())
                lectures.note.first { it?.step is LecturesModel.Text.Shown }
                page.cancel()
            }
        }

        offMain { graph.store.changeHub() }

        waitFor { lectures.open.value == null }
        waitFor { lectures.note.value == null }
    }

    /** Nothing was purged, so none is to be called gone, and the file of the Hub before is not to stay on the screen. */
    @Test
    fun `moving to another Hub closes at once what is open in "Hub의 자료", the Inbox and the cards`() {
        val bytes = "%PDF-1.7 과제".toByteArray()
        val sha = digest(bytes)
        File(File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }, sha).writeBytes(bytes)
        val page = Locator.PdfPage(1, sha, 1)
        graph.materialsModel.view(MaterialsModel.Subject.Cited(sha, "과제.pdf"))
        graph.citations.cite(page)
        graph.cardCitations.cite(page, answeredCard())
        val viewers = listOf(graph.materialsModel.session, graph.citations.evidence.material, graph.cardCitations.evidence.material)
        for (viewer in viewers) waitFor { viewer.value?.step is MaterialsModel.Step.Showing }

        offMain { graph.store.changeHub() }

        for (viewer in viewers) waitFor { viewer.value == null }
    }

    /** A card asked about whose answer shows, as only its evidence opens; how "카드 복습" names it. */
    private fun answeredCard(): String {
        offMain { graph.db.cache().put(HubRows.flashcard(71, "스택은 무엇인가?")) }
        return runBlocking {
            withTimeout(10_000) { graph.cards.deck.first { it?.due?.isNotEmpty() == true } }
            assertTrue(graph.cards.start(null, every = true))
            graph.cards.reveal(HubRows.id(71))
            graph.cards.state.value.answered!!
        }
    }

    /**
     * #17 decision 14: a file opens the rendition with handwriting wherever it is opened from, and evidence the very PDF it
     * cites; the handwriting on that PDF is there in all of them.
     */
    @Test
    fun `every way a PDF opens shows its handwriting, and a file its rendition with handwriting`() {
        val (deck, old, new, overlay) = listOf("c1", "c2", "c3", "c4").map { it.repeat(32) }
        val strokes = "c5".repeat(32)
        offMain {
            for (row in listOf(
                HubRows.lecture(1, "3주차", course = 5),
                HubRows.course(5, "자료구조"),
                HubRows.captured(30, "2026-03-01T00:00:00.000Z", origin = "import"),
                HubRows.attachment(31, 30, deck, "file", "3주차.pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
                HubRows.relation("attachment:${HubRows.id(31)}", "about", "item:${HubRows.id(1)}"),
                HubRows.artifact(41, "rendition", "blob:$deck", old, "2026-03-02T05:00:00.000Z"),
                HubRows.artifact(42, "rendition", "blob:$deck", new, "2026-03-03T05:00:00.000Z"),
                HubRows.layer(51, old, 1, strokes),
                HubRows.overlay(61, strokes, overlay),
            )) graph.db.cache().put(row)
            val copies = File(app.filesDir, AppGraph.HUB_COPIES).apply { mkdirs() }
            for (blob in listOf(old, new, overlay)) File(copies, blob).writeText("%PDF-1.7")
        }
        val lectures = graph.lectures
        val files = runBlocking {
            withTimeout(10_000) {
                lectures.open(lectures.list.filterNotNull().first { it.courses.isNotEmpty() }.courses.single().lectures.single())
                lectures.detail.filterNotNull().first { it.files.isNotEmpty() }.files
            }
        }

        lectures.view(files.single())
        graph.materialsModel.view(runBlocking { withTimeout(10_000) { graph.materialsModel.entries.first { it.isNotEmpty() } } }.single())
        graph.citations.cite(Locator.PdfPage(1, old, 1))
        graph.cardCitations.cite(Locator.PdfPage(1, old, 1), answeredCard())

        val opens = mapOf(
            "강의" to lectures.material,
            "Hub의 자료" to graph.materialsModel.session,
            "Inbox" to graph.citations.evidence.material,
            "카드" to graph.cardCitations.evidence.material,
        )
        for ((where, open) in opens) {
            val shown = runBlocking { withTimeoutOrNull(10_000) { open.first { it?.ink?.pages?.isNotEmpty() == true } } }
            assertEquals(where, old, (shown?.step as? MaterialsModel.Step.Showing)?.file?.name)
            assertEquals(where, listOf(overlay), shown?.ink?.pages?.get(0)?.layers?.map { it.drawn?.file?.name })
        }
    }

    /** The copies of overlays go the way of every other copy: with what named them. */
    @Test
    fun `a copy of an overlay stays while its Artifact is here, and goes with it`() {
        val overlay = "c4".repeat(32)
        val row = HubRows.overlay(61, "c5".repeat(32), overlay)
        val copy = File(File(app.filesDir, AppGraph.HUB_COPIES).apply { mkdirs() }, overlay).apply { writeText("%PDF-1.7") }
        fun pulled(since: Long) = offMain { graph.store.applyPage(ChangesPage(HUB_ID, EPOCH, emptyList(), nextSince = since, hasMore = false)) }
        offMain {
            graph.store.knowHub(HUB_ID, EPOCH)
            graph.db.cache().put(row)
        }
        pulled(1)
        assertTrue(copy.exists())

        offMain { graph.db.cache().remove(row.entity, row.id) }
        pulled(2)

        assertFalse(copy.exists())
    }

    /** A purge answers a request to delete: what "Hub의 자료" has open of it closes, once the whole feed says so. */
    @Test
    fun `a material open is closed once the whole feed was read and nothing names its Blob`() {
        val bytes = "%PDF-1.7 과제".toByteArray()
        val sha = digest(bytes)
        File(File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }, sha).writeBytes(bytes)
        val row = HubRows.attachment(31, 30, sha, "file", "과제.pdf", "application/pdf")
        offMain {
            graph.store.knowHub(HUB_ID, EPOCH)
            graph.db.cache().put(row)
        }
        val materials = graph.materialsModel
        materials.view(runBlocking { withTimeout(10_000) { materials.entries.first { it.isNotEmpty() } } }.single())
        waitFor { materials.session.value?.step is MaterialsModel.Step.Showing }

        offMain { graph.db.cache().remove(row.entity, row.id) }
        Thread.sleep(200)
        assertTrue(materials.session.value?.step is MaterialsModel.Step.Showing)
        offMain { graph.store.applyPage(ChangesPage(HUB_ID, EPOCH, emptyList(), nextSince = 1, hasMore = false)) }

        waitFor { materials.session.value?.step !is MaterialsModel.Step.Showing }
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
    fun `clearing the downloaded material, or moving to another Hub, forgets the excerpts read`() {
        val page = "<p>신청은 3월 16일까지입니다.</p>".toByteArray()
        val snapshot = digest(page)
        val body = """{"blob":"$snapshot","blocks":[{"block_type":"paragraph","id":"${"ab".repeat(32)}","refs":[{"block_index":0,""" +
            """"blob":"$snapshot","heading_path":[],"kind":"doc_path","v":1}],"text":"신청은 3월 16일까지입니다."}],""" +
            """"extractor":{"id":"html","params":{},"version":"1"},"v":1}"""
        val sha = digest(body.toByteArray())
        File(File(app.filesDir, AppGraph.BLOBS).apply { mkdirs() }, sha).writeBytes(body.toByteArray())
        val head = Excerpts.Ask(snapshot, Excerpts.Extraction("00000000-0000-4000-8000-000000000041", sha), null)
        val read = { runBlocking { withTimeout(10_000) { graph.excerpts.of(head).last() } } }

        assertEquals(Excerpt.Shown("신청은 3월 16일까지입니다.", cut = false), read())
        graph.settingsModel.clearDownloaded()
        waitFor { graph.settingsModel.state.value.copiesCleared }

        assertEquals(null, graph.excerpts.kept(head))

        assertEquals(Excerpt.Shown("신청은 3월 16일까지입니다.", cut = false), read())
        offMain { graph.store.changeHub() }

        assertEquals(null, graph.excerpts.kept(head))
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

    /** A body that says it is [size] long and holds nothing: what comes after the headers is never read. */
    private class Unread(private val size: Long) : ResponseBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = size

        override fun source(): BufferedSource = Buffer()
    }

    private fun linked(url: String) = PairingVault(File(app.noBackupFilesDir, AppGraph.VAULT), GcmSealer { key })
        .write(PairingVault.Record(url.toHttpUrl(), HUB_ID, DEVICE_ID, "fake-token"))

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
        val LARGE = "ab".repeat(32)
        const val EXPORTED = "00000000-0000-4000-8000-000000000051"
        const val HUB_ID = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val DEVICE_ID = "7d444840-9dc0-4c8a-9a1b-2a3b4c5d6e7f"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
        const val KEPT_UNNAMED = "kept-unnamed"
    }
}
