package campuslife.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Parcel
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
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.Thing
import campuslife.android.search.Hit
import campuslife.android.search.Shelf
import campuslife.android.ui.CampusModel.Editing
import campuslife.android.ui.CourseDraft
import campuslife.android.ui.DeletingModel
import campuslife.android.ui.TestClock
import campuslife.android.ui.toBundle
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
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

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
        Trace.SEARCH -> graph.search.holding().any { SECRET in it }
        Trace.NOTE_DRAFTS -> filesWithSecret(AppGraph.NOTE_DRAFTS).isNotEmpty()
        Trace.FORMS -> words().any { SECRET in it }
        Trace.NOTIFICATIONS -> notifications.activeNotifications.any { SECRET in it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }
    }

    /** What each model keeps of what the user typed or was shown, and would save with the screen. */
    private fun words(): List<String> = graph.run {
        listOf(
            agenda.creator.typed(), cards.writer.typed(), inbox.begun.value, renaming.asked.value, campus.forms.value, trash.state.value.undo, binding.state.value.undo?.to,
            lectures.open.value, lectures.material.value, stock.open.value, stock.evidence.material.value,
            searchDetails.lectures.open.value, searchDetails.stock.open.value, searchDetails.stock.evidence.material.value, citations.state.value, citations.evidence.material.value,
            deleting.state.value, quickNote.state.value,
            (notes.waiting.value.values + listOfNotNull(notes.open.value)).map { it.typed },
        ).map { "$it" } + saved()
    }

    /** The saved state of each, as the system writes it. */
    private fun saved(): List<String> = graph.run {
        listOfNotNull(agenda.creator.saved(), agenda.editor.saved(), cards.writer.saved(), renaming.saved(), inbox.begun.value.toBundle(), lectures.saved(), stock.saved(), unnamed.saved(), notes.saved(), search.saved())
    }.map { bundle ->
        val parcel = Parcel.obtain().apply { writeBundle(bundle) }
        val bytes = parcel.marshall()
        parcel.recycle()
        // Text is written in two bytes a letter, and where it begins is not told.
        String(bytes, Charsets.UTF_16LE) + String(bytes.copyOfRange(1, bytes.size), Charsets.UTF_16LE) + String(bytes, Charsets.UTF_8)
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
        // A note made of it, with more typed on it than is stored: open, and as it was closed on a full disk.
        val note = graph.owner.write {
            createItem(ItemData(ItemKind.NOTE, "$SECRET 노트", body = "$SECRET 글", fields = JsonObject(emptyMap()))).also {
                apply(CreateRelation(UUID.randomUUID().toString(), "item:$it|evidence|capture:$text", RelationData("item:$it", RelationType.EVIDENCE, "capture:$text")))
            }
        }
        graph.notes.open(note)
        until { graph.notes.open.value != null }
        graph.notes.open.value!!.body.edit { append(" 더") }
        graph.notes.keep()
        until { filesWithSecret(AppGraph.NOTE_DRAFTS).isNotEmpty() }
        File(app.filesDir, "${AppGraph.NOTE_DRAFTS}/$note.json.partial").writeText(SECRET)
        // Half changed, and left for another.
        graph.agenda.creator.change(graph.items.items().single { it.kind == ItemKind.TASK })
        graph.agenda.creator.type { it.copy(body = "짧게") }
        graph.agenda.creator.setAside()
        // Made into no Item yet, each from what its Capture says.
        val noted = graph.captures.capture(Origin(OriginType.SHARE), listOf(incoming("$SECRET 메모의 사진", AttachmentRole.PHOTO)), url = "https://example.invalid/$SECRET", userNote = "$SECRET 메모")
        for (capture in listOf(text, noted)) graph.inbox.type(capture) { it.copy(title = "$SECRET 정리", kind = "task") }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        graph.alarms.replan()
        shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.map { shadowOf(it.operation).savedIntent }
            .filter { it.action == AlarmScheduler.ACTION_FIRE }.forEach(graph.alarms::fired)
        runBlocking { graph.excerpts.of(ask()).last() }
        // Typed in part: the words typed are the user's own and stay, what was found does not.
        Shelf(app).answer(SECRET.take(2))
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

    /** A half-typed name, a form of a course, what can be taken back and what is open all say it. */
    @Test
    fun `no model keeps the name of a lecture, a course or a file that is deleted for good`() = offMain {
        fun make(kind: ItemKind, title: String, fields: String) = graph.items.create(ItemData(kind, title, fields = wireJson.parseToJsonElement(fields).jsonObject))
        val course = make(ItemKind.COURSE, "$SECRET 과목", "{}")
        val lecture = make(ItemKind.LECTURE_SESSION, "$SECRET 강의", """{"course_id":"$course","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
        val capture = graph.captures.capture(Origin(OriginType.IMPORT), listOf(incoming("자료", AttachmentRole.FILE, "$SECRET.txt")))
        val file = runBlocking { Lectures(graph.db, graph.items).observeStock().first() }.of(capture).single() as Thing.File

        until { graph.campus.timetable.value.courses.isNotEmpty() }
        val draft = CourseDraft.of(graph.campus.timetable.value.courses.single())
        graph.campus.edit(Editing.Course(course, draft))
        graph.campus.type(Editing.Course(course, draft.copy(room = "새 강의실")))
        val named = Lecture(lecture, "$SECRET 강의", LocalDate.parse("2026-03-02"), course)
        graph.lectures.open(named)
        graph.binding.bind(file, named)
        until { graph.binding.state.value.undo != null }
        graph.stock.evidence.view(file.entry)
        graph.renaming.lecture(lecture)
        until { graph.stock.evidence.material.value != null && graph.renaming.asked.value != null }
        for (id in listOf(course, lecture)) graph.trash.throwAway(id, "$SECRET 항목")
        until { graph.trash.state.value.undo?.itemId == lecture }
        assertEquals(6, listOf(graph.campus.forms.value, graph.lectures.open.value, graph.binding.state.value.undo?.to, graph.stock.open.value, graph.renaming.asked.value, graph.trash.state.value).count { SECRET in "$it" })

        graph.renaming.file(file.id)
        until { graph.renaming.asked.value?.of?.id == file.id }
        graph.deleting.ask(file, "$SECRET.txt")
        until { graph.deleting.state.value.asked != null }
        graph.deleting.confirm()
        until { graph.stock.open.value?.name == null && graph.renaming.asked.value == null }
        graph.renaming.lecture(lecture)
        graph.trash.deleteForGood(setOf(course, lecture))

        until { words().none { SECRET in it } }
    }

    /** One may change one's mind for as long as the trash keeps it. */
    @Test
    fun `what is typed over what is in the trash is there as that is restored, the process dead or not, and ends as it goes for good`() = offMain {
        fun make(kind: ItemKind, title: String, fields: String) = graph.items.create(ItemData(kind, title, fields = wireJson.parseToJsonElement(fields).jsonObject))
        val course = make(ItemKind.COURSE, "자료구조", "{}")
        val lecture = make(ItemKind.LECTURE_SESSION, "1강", """{"course_id":"$course","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
        val (task, other) = listOf("보고서", "다른 일").map { make(ItemKind.TASK, it, """{"progress":"planned"}""") }
        val ofLecture = ItemCreate.CARD.copy(lecture = ItemCreate.OfLecture(lecture, "1강"))
        fun typed() = graph.run {
            listOf(
                renaming.asked.value?.typed, agenda.creator.typed().singleOrNull()?.draft?.body, agenda.editor.reminder.value?.date,
                agenda.editor.due.value?.date, cards.writer.typed().singleOrNull()?.draft?.title,
            )
        }
        val all = listOf("트리의 순회", "한 쪽", "2026-03-04", "2026-03-05", "루트란?")
        graph.renaming.lecture(lecture)
        until { graph.renaming.asked.value != null }
        graph.renaming.type(all[0])
        graph.renaming.setAside()
        graph.agenda.creator.run { change(graph.items.item(task)!!); type { it.copy(body = all[1]) }; setAside() }
        graph.agenda.editor.run { typeReminder(task, all[2], ""); startDue(graph.items.item(task)!!); typeDue(all[3], "") }
        graph.cards.writer.run { start(ofLecture); type { it.copy(title = all[4]) }; setAside() }
        for (id in listOf(lecture, task, other)) graph.items.delete(EntityRef(MutableEntity.ITEM, id))

        graph.trash.deleteForGood(setOf(other))
        until { graph.db.cache().get("item", other) == null }
        graph.upkeep.run()
        // The names are in an order of their own, and nothing tells that one was looked at and stays.
        repeat(20) {
            Thread.sleep(20)
            assertEquals(all, typed())
        }

        val saved = graph.run { listOf(renaming.saved(), agenda.creator.saved(), agenda.editor.saved(), cards.writer.saved()) }.map { it!! }
        graph.renaming.close()
        graph.agenda.creator.forget { false }
        graph.agenda.editor.forget { false }
        graph.cards.writer.forget { false }
        graph.cards.writer.cancel()
        graph.renaming.restore(saved[0])
        graph.agenda.restore(saved[1])
        graph.agenda.editor.restore(saved[2])
        graph.cards.writer.restore(saved[3], graph.items::itemOrTrashed)
        until { typed() == all }

        for (id in listOf(lecture, task)) graph.items.restore(EntityRef(MutableEntity.ITEM, id))
        graph.cards.writer.start(ofLecture)
        assertEquals(all[4], graph.cards.writer.form.value?.draft?.title)
        graph.renaming.lecture(lecture)
        until { graph.renaming.asked.value?.run { isOpen && this.typed == all[0] } == true }

        for (id in listOf(lecture, task)) graph.items.delete(EntityRef(MutableEntity.ITEM, id))
        graph.trash.deleteForGood(setOf(lecture, task))
        until { typed().all { it == null } }
    }

    @Test
    fun `no name of what is open in the search is kept after it is deleted for good`() = offMain {
        fun until(holds: () -> Boolean) = runBlocking { withTimeout(10_000) { while (!holds()) delay(20) } }
        val lecture = Shelf(app).item(ItemKind.LECTURE_SESSION, "$SECRET 강의", fields = """{"course_id":"00000001-0000-4000-8000-000000000001","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
        val capture = Shelf(app).file("$SECRET.txt", "자료")
        val file = stock().of(capture).single()
        Shelf(app).answer(SECRET.take(2))
        val details = graph.searchDetails

        graph.search.open(Hit.keyOf(Hit.What.ITEM, lecture))
        until { SECRET in "${details.lectures.open.value}" }
        graph.items.delete(EntityRef(MutableEntity.ITEM, lecture))
        graph.trash.deleteForGood(setOf(lecture))
        until { details.lectures.open.value == null && graph.search.open.value == null }

        graph.search.open(Hit.keyOf(Hit.What.FILE, file.id))
        until { SECRET in "${details.stock.evidence.material.value}" }
        graph.deleting.ask(file, "원본")
        until { graph.deleting.state.value.asked != null }
        graph.deleting.confirm()

        until { words().none { SECRET in it } && graph.search.holding().none { SECRET in it } }
        assertEquals(null, graph.search.open.value)
    }

    /** The app may live on for the thirty days an Item is in the trash. */
    @Test
    fun `what goes for good by itself takes what was typed over it along`() = offMain {
        val item = graph.items.create(ItemData(ItemKind.TASK, "$SECRET 할 일", fields = TaskFields(Progress.PLANNED).toJson()))
        graph.agenda.creator.change(graph.items.items().single())
        graph.agenda.creator.type { it.copy(body = "짧게") }
        graph.agenda.editor.typeReminder(item, "2026-03-05", "08:00")
        graph.items.delete(EntityRef(MutableEntity.ITEM, item))
        graph.owner.letGo(setOf(item))

        graph.upkeep.run()

        assertEquals(emptyList<Any>(), graph.agenda.creator.typed())
        assertEquals(null, graph.agenda.editor.reminder.value)
    }

    /** No one deletes it for good: the daily upkeep finds that its days in the trash are over. */
    @Test
    fun `an item that leaves the trash after thirty days leaves no typed words`() = offMain {
        var passed = Duration.ZERO
        val begun = Instant.parse("2026-03-02T00:00:00Z")
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, TestClock { begun + passed }, elapsed = { passed.toMillis() })))
        val item = graph.items.create(ItemData(ItemKind.TASK, "$SECRET 할 일", fields = TaskFields(Progress.PLANNED).toJson()))
        graph.agenda.creator.change(graph.items.items().single())
        graph.agenda.creator.type { it.copy(body = "$SECRET 적던 것") }
        graph.agenda.editor.typeReminder(item, "2026-03-05", "08:00")
        graph.items.delete(EntityRef(MutableEntity.ITEM, item))
        graph.upkeep.run()
        passed += Duration.ofDays(29)
        graph.upkeep.run()
        assertTrue("it can still be taken back", words().any { SECRET in it })

        passed += Duration.ofDays(2)
        graph.upkeep.run()

        assertEquals(null, graph.db.cache().get("item", item))
        assertEquals(emptyList<String>(), words().filter { SECRET in it || item in it })
        assertEquals(null, graph.agenda.editor.reminder.value)
    }

    /** What can be taken back names them, and would for the ten seconds it stands. */
    @Test
    fun `no undo names a lecture that goes for good`() = offMain {
        fun make(kind: ItemKind, title: String, fields: String) = graph.items.create(ItemData(kind, title, fields = wireJson.parseToJsonElement(fields).jsonObject))
        val course = make(ItemKind.COURSE, "자료구조", "{}")
        val lecture = make(ItemKind.LECTURE_SESSION, "$SECRET 강의", """{"course_id":"$course","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")
        val capture = graph.captures.capture(Origin(OriginType.IMPORT), listOf(incoming("자료", AttachmentRole.FILE, "자료.txt")))
        val file = runBlocking { Lectures(graph.db, graph.items).observeStock().first() }.of(capture).single()
        graph.binding.bind(file, Lecture(lecture, "$SECRET 강의", LocalDate.parse("2026-03-02"), course))
        runBlocking { withTimeout(10_000) { graph.binding.state.first { it.undo != null } } }
        graph.trash.throwAway(lecture, "$SECRET 강의")
        runBlocking { withTimeout(10_000) { graph.trash.state.first { it.undo != null } } }
        graph.owner.letGo(setOf(lecture))

        graph.upkeep.run()

        assertEquals(listOf(null, null), listOf(graph.binding.state.value.undo, graph.trash.state.value.undo))
    }

    private fun captureOf(id: String) = wireJson.decodeFromString(Capture.serializer(), graph.db.cache().get("capture", id)!!.data)

    private fun until(holds: () -> Boolean) = runBlocking { withTimeout(10_000) { while (!holds()) delay(20) } }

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
