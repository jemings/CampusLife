package campuslife.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.android.data.Excerpts
import campuslife.android.data.Lectures
import campuslife.android.data.Trace
import campuslife.android.data.createItem
import campuslife.android.data.everything
import campuslife.android.lectures.Thing
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.CloudPolicy
import campuslife.wire.CreateRelation
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Progress
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.TaskFields
import campuslife.wire.wireJson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.concurrent.thread

/**
 * After a deletion for good no place the app has holds a byte or a word of it. The places are those of [Trace], which the deletion
 * goes through too; and beside that list every file of the app is read, whatever wrote it.
 */
@RunWith(AndroidJUnit4::class)
class EveryTraceTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private lateinit var graph: AppGraph

    /** The page whose text the excerpt is of. */
    private val page = "ab".repeat(32)

    @Before
    fun open() {
        awaitUpkeep()
        graph = AppGraph(app)
    }

    /** Whether [place] holds the [SECRET], which is in the bytes and the words of each original here. */
    private fun holds(place: Trace): Boolean = when (place) {
        Trace.RECORDING_FOLDER -> filesWithSecret(AppGraph.RECORDINGS).isNotEmpty()
        Trace.PHOTO_FOLDER -> filesWithSecret(AppGraph.PHOTOS).isNotEmpty()
        Trace.ROWS -> SECRET in graph.db.everything().getValue("entity_cache").toString()
        Trace.OUTBOX -> SECRET in graph.db.everything().getValue("mutation_outbox").toString()
        Trace.FILE -> filesWithSecret(AppGraph.BLOBS).isNotEmpty()
        Trace.DATABASE_FILE -> filesWithSecret(AppGraph.STORE).isNotEmpty()
        Trace.EXCERPTS -> graph.excerpts.kept(ask()) != null
        Trace.NOTIFICATIONS -> notifications.activeNotifications.any { SECRET in it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }
    }

    /** The files under [folder] of the app that hold the [SECRET]. */
    private fun filesWithSecret(folder: String = ""): List<String> {
        val sought = String(SECRET.toByteArray(), Charsets.ISO_8859_1)
        // Beside filesDir is what the platform keeps for the app: its preferences, its cache and its databases.
        val root = if (folder.isEmpty()) app.dataDir else File(app.filesDir, folder)
        return root.walk().filter { it.isFile && sought in it.readText(Charsets.ISO_8859_1) }.map { it.path }.toList()
    }

    private fun incoming(content: String, role: AttachmentRole, name: String? = null) =
        Incoming({ content.byteInputStream() }, NewFile(role, CloudPolicy.LOCAL_ONLY, filename = name, seq = 0L.takeIf { role == AttachmentRole.AUDIO_SEGMENT }))

    private fun ask() = Excerpts.Ask(page, Excerpts.Extraction(PAGE_TEXT, EXTRACTION_SHA), null)

    /** A sound, a photo and two files, with their secret in every place there is; returns the four Captures. */
    private fun fill(): List<String> {
        val sound = graph.captures.capture(Origin(OriginType.RECORD), listOf(incoming("$SECRET 소리", AttachmentRole.AUDIO_SEGMENT)))
        File(app.filesDir, "${AppGraph.RECORDINGS}/$sound").mkdirs()
        File(app.filesDir, "${AppGraph.RECORDINGS}/$sound/seg-00000.m4a").writeText("$SECRET 소리")
        val photo = graph.captures.capture(Origin(OriginType.CAMERA), listOf(incoming("$SECRET 사진", AttachmentRole.PHOTO)))
        val shot = File(app.filesDir, "${AppGraph.PHOTOS}/1772413200000-${UUID.randomUUID()}").apply { mkdirs() }
        File(shot, "photo.jpg").writeText("$SECRET 사진")
        val text = graph.captures.capture(Origin(OriginType.SHARE), listOf(incoming("$SECRET 글", AttachmentRole.TEXT)))
        val file = graph.captures.capture(Origin(OriginType.IMPORT), listOf(incoming(EXTRACTION, AttachmentRole.FILE, "$SECRET.json")))
        File(app.filesDir, "${AppGraph.BLOBS}/incoming-1.part").writeText("$SECRET 사진")
        val fields = TaskFields(Progress.PLANNED, reminders = listOf(Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS))).toJson()
        graph.owner.write {
            val made = createItem(ItemData(ItemKind.TASK, "$SECRET 할 일", body = "$SECRET 글", fields = fields))
            apply(CreateRelation(UUID.randomUUID().toString(), "item:$made|evidence|capture:$text", RelationData("item:$made", RelationType.EVIDENCE, "capture:$text")))
        }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        graph.alarms.replan()
        shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.map { shadowOf(it.operation).savedIntent }
            .filter { it.action == AlarmScheduler.ACTION_FIRE }.forEach(graph.alarms::fired)
        runBlocking { graph.excerpts.of(ask()).last() }
        return listOf(sound, photo, text, file)
    }

    @Test
    fun `what is deleted for good is in no place any more, and in no file of the app`() = offMain {
        val captures = fill()
        assertEquals("the places that never held it, so that this shows nothing of them", emptyList<Trace>(), Trace.entries.filterNot(::holds))

        for (capture in captures) {
            val thing: Thing = runBlocking { Lectures(graph.db, graph.items).observeStock().first() }.of(capture).single()
            graph.deleting.ask(thing, "원본")
            val asked = runBlocking { withTimeout(10_000) { graph.deleting.state.mapNotNull { it.asked }.first() } }
            assertEquals("all that was made of it goes along", asked.plan.made.map { it.id }.toSet(), asked.together)
            graph.deleting.confirm()
        }
        // What is asked waits for the deletion before it.
        val gone = Thing.Words(wireJson.decodeFromString(Capture.serializer(), graph.db.cache().rowsOf("capture").first().data))
        graph.deleting.ask(gone, "원본")
        runBlocking { withTimeout(10_000) { graph.deleting.state.first { it.told != null } } }

        assertEquals(emptyList<Trace>(), Trace.entries.filter(::holds))
        assertEquals(emptyList<String>(), filesWithSecret())
        assertEquals("the Captures stay", captures.toSet(), graph.db.cache().rowsOf("capture").map { it.id }.toSet())
    }

    /** Room refuses the main thread. */
    private fun offMain(work: () -> Unit) {
        var failure: Throwable? = null
        thread { failure = runCatching(work).exceptionOrNull() }.join()
        failure?.let { throw it }
    }

    private companion object {
        const val SECRET = "비밀하나"
        const val PAGE_TEXT = "00000000-0000-4000-8000-000000000041"
        val EXTRACTION = """{"blob":"${"ab".repeat(32)}","blocks":[{"block_type":"paragraph","id":"${"cd".repeat(32)}","refs":[{"block_index":0,""" +
            """"blob":"${"ab".repeat(32)}","heading_path":[],"kind":"doc_path","v":1}],"text":"$SECRET 본문"}],"extractor":{"id":"html","params":{},"version":"1"},"v":1}"""
        val EXTRACTION_SHA = MessageDigest.getInstance("SHA-256").digest(EXTRACTION.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
