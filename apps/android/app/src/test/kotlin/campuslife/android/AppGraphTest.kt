package campuslife.android

import android.app.AlarmManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.alarm.ClassAlarms
import campuslife.android.data.BlobEvent
import campuslife.android.data.CachedRow
import campuslife.android.data.CaptureOutbox
import campuslife.android.link.GcmSealer
import campuslife.android.link.PairingVault
import campuslife.android.sync.SyncOutcome
import campuslife.android.sync.SyncScheduler
import campuslife.android.ui.CourseDraft
import campuslife.android.ui.SlotDraft
import campuslife.wire.AttachmentRole
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.ChangesPage
import campuslife.wire.CloudPolicy
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.TimeZone
import javax.crypto.KeyGenerator
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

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
        graph.campus.saveCourse(null, everyDay())

        waitFor { classAlarms() > 0 }
    }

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

    @Test
    fun `the end of a pass plans the alarms again, whatever its outcome`() {
        linked("https://127.0.0.1:9/")
        graph.campus.saveCourse(null, everyDay())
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

    /** A course meeting at noon every day of the coming week in the display zone. */
    private fun everyDay(): CourseDraft {
        val today = LocalDate.now(ZoneId.of("Asia/Seoul"))
        return CourseDraft(title = "자료구조", slots = listOf(SlotDraft((1..7).toSet(), "12:00", "13:00", today.toString(), today.plusDays(7).toString())))
    }

    private fun linked(url: String) = PairingVault(File(app.noBackupFilesDir, AppGraph.VAULT), GcmSealer { key })
        .write(PairingVault.Record(url.toHttpUrl(), HUB_ID, DEVICE_ID, "fake-token"))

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

    private companion object {
        const val HUB_ID = "c56a4180-65aa-42ec-a945-5fd21dec0538"
        const val DEVICE_ID = "7d444840-9dc0-4c8a-9a1b-2a3b4c5d6e7f"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
    }
}
