package campuslife.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.agenda.ItemCreate
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.data.BlobFiles
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.android.data.EntityRef
import campuslife.android.data.Excerpts
import campuslife.android.data.Lectures
import campuslife.android.data.Trace
import campuslife.android.data.UnnamedOriginals
import campuslife.android.data.createItem
import campuslife.android.data.everything
import campuslife.android.data.lose
import campuslife.android.lectures.Thing
import campuslife.android.ui.DeletingModel
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.CloudPolicy
import campuslife.wire.CreateRelation
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.Progress
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.TaskFields
import campuslife.wire.wireJson
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private val graph get() = app.graph

    /** The page whose text the excerpt is of. */
    private val page = "ab".repeat(32)

    @Before
    fun open() = awaitUpkeep()

    /** Whether [place] holds the [SECRET], which is in the bytes and the words of each original here. */
    private fun holds(place: Trace): Boolean = when (place) {
        Trace.RECORDING_FOLDER -> filesWithSecret(AppGraph.RECORDINGS).isNotEmpty()
        Trace.PHOTO_FOLDER -> filesWithSecret(AppGraph.PHOTOS).isNotEmpty()
        Trace.ROWS -> SECRET in graph.db.everything().getValue("entity_cache").toString()
        Trace.OUTBOX -> SECRET in graph.db.everything().getValue("mutation_outbox").toString()
        Trace.FILE -> filesWithSecret(AppGraph.BLOBS).isNotEmpty()
        Trace.DATABASE_FILE -> filesWithSecret(AppGraph.STORE).isNotEmpty()
        Trace.EXCERPTS -> graph.excerpts.kept(ask()) != null
        Trace.FORMS -> SECRET in "${graph.agenda.creator.typed()}"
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

    /** A sound, a photo, two files and a quick note with a photo, with their secret in every place there is; returns the five Captures. */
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
        // Half changed, and left for another.
        graph.agenda.creator.change(graph.items.items().single())
        graph.agenda.creator.type { it.copy(body = "짧게") }
        graph.agenda.creator.setAside()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        graph.alarms.replan()
        shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.map { shadowOf(it.operation).savedIntent }
            .filter { it.action == AlarmScheduler.ACTION_FIRE }.forEach(graph.alarms::fired)
        runBlocking { graph.excerpts.of(ask()).last() }
        val noted = graph.captures.capture(Origin(OriginType.SHARE), listOf(incoming("$SECRET 메모의 사진", AttachmentRole.PHOTO)), url = "https://example.invalid/$SECRET", userNote = "$SECRET 메모")
        return listOf(sound, photo, text, file, noted)
    }

    private fun sealedSound(sound: String): Pair<String, File> {
        val capture = graph.captures.capture(Origin(OriginType.RECORD), listOf(incoming(sound, AttachmentRole.AUDIO_SEGMENT)))
        return capture to File(app.filesDir, "${AppGraph.RECORDINGS}/$capture/seg-00000.m4a").apply { parentFile!!.mkdirs(); writeText(sound) }
    }

    /** Asks to delete [thing] and says yes, and then waits [until] so. */
    private fun delete(thing: Thing, until: suspend () -> Unit) = runBlocking {
        withTimeout(10_000) {
            graph.deleting.ask(thing, "원본")
            graph.deleting.state.first { it.asked != null }
            graph.deleting.confirm()
            until()
        }
    }

    private fun stock() = runBlocking { Lectures(graph.db, graph.items).observeStock().first() }

    private fun originals(): Set<String> = File(app.filesDir, AppGraph.BLOBS).list()!!.toSet()

    /** What stays there would be taken in anew by the next start, and what was deleted for good would be back. */
    @Test
    fun `what cannot be deleted where it came from keeps the original and its rows whole, and the user is told`() = offMain {
        val (sound, segment) = sealedSound("소리")
        val photo = graph.captures.capture(Origin(OriginType.CAMERA), listOf(incoming("사진", AttachmentRole.PHOTO)))
        val picture = File(app.filesDir, "${AppGraph.PHOTOS}/1772413200000-${UUID.randomUUID()}/photo.jpg").apply { parentFile!!.mkdirs(); writeText("사진") }
        val rows = graph.db.everything()

        for ((capture, left) in listOf(sound to segment, photo to picture)) {
            check(left.parentFile!!.setWritable(false))
            try {
                delete(stock().of(capture).single()) { graph.deleting.state.first { it.told == DeletingModel.Told(DeletingModel.Why.FAILED, "원본") } }
            } finally {
                left.parentFile!!.setWritable(true)
            }
        }

        assertEquals(rows, graph.db.everything())
        assertEquals(setOf(segment, picture).map(BlobFiles::sha256Of).toSet(), originals())
    }

    /** The database was lost with the Capture of the recording, and its folder could not be revived yet. */
    @Test
    fun `an original no row names is not brought back by what is left of it where it was recorded`() = offMain {
        val (_, segment) = sealedSound("남은 소리")
        graph.db.lose()
        val thing = runBlocking { UnnamedOriginals(graph.owner, BlobFiles(File(app.filesDir, AppGraph.BLOBS))).observe().first() }.things.single()

        delete(thing) { while (originals().isNotEmpty()) delay(20) }

        assertFalse(segment.exists())
        graph.recordings.recover()
        assertEquals(emptyList<Thing>(), stock().things)
    }

    @Test
    fun `what is deleted for good is in no place any more, and in no file of the app`() = offMain {
        val captures = fill()
        assertEquals("the places that never held it, so that this shows nothing of them", emptyList<Trace>(), Trace.entries.filterNot(::holds))

        val noted = Thing.Words(captureOf(captures.last()))

        for (capture in captures) {
            val words = Thing.Words(captureOf(capture))
            val thing = if (words.text.isNotEmpty()) words else stock().of(capture).single()
            graph.deleting.ask(thing, "원본")
            val asked = runBlocking { withTimeout(10_000) { graph.deleting.state.mapNotNull { it.asked }.first() } }
            assertEquals("all that was made of it goes along", asked.plan.made.map { it.id }.toSet(), asked.together)
            graph.deleting.confirm()
        }
        // What is asked waits for the deletion before it.
        graph.deleting.ask(noted, "원본")
        runBlocking { withTimeout(10_000) { graph.deleting.state.first { it.told != null } } }

        assertEquals(emptyList<Trace>(), Trace.entries.filter(::holds))
        assertEquals(emptyList<String>(), filesWithSecret())
        assertEquals("the Captures whose originals went stay, and the one with the note does not", captures.dropLast(1).toSet(), graph.db.cache().rowsOf("capture").map { it.id }.toSet())
    }

    /** It is on no screen as it waits, and is saved as the app is put away. */
    @Test
    fun `a card half made for a lecture that is deleted for good says nothing of it any more`() = offMain {
        fun make(kind: ItemKind, title: String, fields: String) = graph.items.create(ItemData(kind, title, fields = wireJson.parseToJsonElement(fields).jsonObject))
        val course = make(ItemKind.COURSE, "자료구조", "{}")
        val lecture = make(ItemKind.LECTURE_SESSION, SECRET, """{"course_id":"$course","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
        val writer = graph.cards.writer
        writer.start(ItemCreate.CARD.copy(courseId = course, lecture = ItemCreate.OfLecture(lecture, SECRET)))
        writer.type { it.copy(title = "루트란?") }
        writer.setAside()
        graph.items.delete(EntityRef(MutableEntity.ITEM, lecture))

        graph.trash.deleteForGood(setOf(lecture))

        runBlocking { withTimeout(10_000) { while (SECRET in "${writer.typed()}") delay(20) } }
        assertEquals(listOf("루트란?"), writer.typed().map { it.draft.title })
    }

    private fun captureOf(id: String) = wireJson.decodeFromString(Capture.serializer(), graph.db.cache().get("capture", id)!!.data)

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
