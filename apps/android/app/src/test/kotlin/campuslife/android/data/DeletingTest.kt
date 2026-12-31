package campuslife.android.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.android.lectures.Thing
import campuslife.owner.contentOfWhatIsGone
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.CreateRelation
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.time.Duration
import java.util.UUID

/** What is deleted for good is what the user was told of, all of it and nothing else (D53). */
@RunWith(AndroidJUnit4::class)
class DeletingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var phone: Phone
    private lateinit var review: Review
    private lateinit var deleting: Deleting
    private val cleared = mutableListOf<Pair<Trace, Deleting.Gone>>()

    @Before
    fun open() {
        phone = Phone(folder.root)
        review = Review(phone.owner, phone.files)
        deleting = Deleting(phone.owner) { place, gone -> cleared += place to gone }
    }

    @After
    fun close() = phone.close()

    private fun text(vararg texts: String, note: String? = null) = phone.captures.capture(
        Origin(OriginType.SHARE),
        texts.map { Incoming({ it.byteInputStream() }, NewFile(AttachmentRole.TEXT, CloudPolicy.LOCAL_ONLY, declaredMime = "text/plain")) },
        userNote = note,
    )

    private fun photo(content: String) =
        phone.captures.capture(Origin(OriginType.CAMERA), listOf(Incoming({ content.byteInputStream() }, PHOTO)))

    private fun recording(sounds: List<String>, photos: List<String> = emptyList()) = phone.captures.capture(
        Origin(OriginType.RECORD),
        sounds.mapIndexed { at, sound -> Incoming({ sound.byteInputStream() }, NewFile(AttachmentRole.AUDIO_SEGMENT, CloudPolicy.LOCAL_ONLY, seq = at.toLong())) } +
            photos.map { Incoming({ it.byteInputStream() }, PHOTO) },
    )

    private fun things(capture: String): List<Thing> = runBlocking { Lectures(phone.db, phone.items).observeStock().first() }.of(capture)

    private fun thing(capture: String): Thing = things(capture).first()

    /** What the user is told of [thing] as they ask to delete it. */
    private fun asked(thing: Thing): Deleting.Plan = (deleting.plan(thing) as Deleting.Answer.Ask).plan

    private fun task(capture: String, title: String): String = review.makeItem(capture, title, ItemKind.TASK)!!

    /** An Item made of [capture] as well, which is out of the Inbox by then. */
    private fun alsoMade(capture: String, title: String, body: String, type: RelationType = RelationType.EVIDENCE): String = phone.owner.write {
        val id = createItem(ItemData(ItemKind.NOTE, title, body = body, fields = JsonObject(emptyMap())))
        val relation = RelationData("item:$id", type, "capture:$capture")
        apply(CreateRelation(UUID.randomUUID().toString(), "${relation.from}|${type.value}|${relation.to}", relation))
        id
    }

    private fun throwAway(id: String) = phone.items.delete(EntityRef(MutableEntity.ITEM, id))

    private fun body(id: String): String? = phone.items.item(id)!!.row["body"]?.jsonPrimitive?.contentOrNull

    private fun original(content: String): String = phone.files.all().single { phone.files.file(it).readText() == content }

    private fun assertNothingLeftOf(words: String) {
        assertFalse(words, words in phone.db.everything().toString())
        assertEquals(emptyList<String>(), contentOfWhatIsGone(RoomSeededStore(phone.db).state()))
        assertEquals(emptyList<String>(), phone.db.broken())
        assertFalse("a file", phone.files.all().any { words in phone.files.file(it).readText() })
    }

    @Test
    fun `the user is told of the Items made of it, and those chosen go with it, words and all`() {
        val capture = text("비밀 하나를 적은 글", note = "남는 메모")
        val goes = task(capture, "함께 지울 일")
        val stays = alsoMade(capture, "남길 메모", "비밀 아닌 말")
        alsoMade(capture, "만든 것이 아닌 항목", "이 글에 대한 내 생각", RelationType.ABOUT)
        val other = photo("다른 사진")

        val plan = asked(thing(capture))
        assertEquals(setOf(original("비밀 하나를 적은 글")), plan.originals)
        assertEquals(listOf("남길 메모" to false, "함께 지울 일" to false), plan.made.map { it.title to it.isTrashed }.sortedBy { it.first })
        assertTrue("the note typed with it stays, and is told of", plan.wordsStay)

        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(thing(capture), plan, setOf(goes)))

        assertNothingLeftOf("비밀 하나")
        assertEquals(setOf("남길 메모", "만든 것이 아닌 항목"), phone.items.items().map { it.title }.toSet())
        assertEquals("비밀 아닌 말", body(stays))
        assertTrue("the Capture stays", "남는 메모" in phone.db.everything().toString())
        assertEquals(setOf(original("다른 사진")), phone.files.all())
        assertEquals(1, things(other).size)
        val gone = Deleting.Gone(plan.originals, emptySet())
        assertEquals(listOf(Trace.RECORDING_FOLDER, Trace.PHOTO_FOLDER, Trace.EXCERPTS, Trace.NOTIFICATIONS).map { it to gone }, cleared)
    }

    @Test
    fun `a recording goes whole, and the photos taken in it stay`() {
        val capture = recording(listOf("첫 구간", "둘째 구간"), listOf("칠판 사진"))
        val another = recording(listOf("다른 강의"))
        val sound = things(capture).single { it is Thing.Sound }

        val plan = asked(sound)
        assertEquals(1, plan.photosStay)
        assertEquals(setOf("첫 구간", "둘째 구간").map(::original).toSet(), plan.originals)

        deleting.delete(sound, plan, emptySet())

        assertEquals(setOf("칠판 사진", "다른 강의").map(::original).toSet(), phone.files.all())
        assertEquals(listOf(true), things(capture).map { it is Thing.Photo })
        assertEquals(1, things(another).size)
        assertEquals(setOf(setOf(capture)), cleared.map { (_, gone) -> gone.recordings }.toSet())
    }

    /** Nothing can be made of it, and nothing on its card would tell what it was. */
    @Test
    fun `a Capture with nothing left waits in the Inbox no more, and one with a note still does`() {
        val (empty, noted) = listOf(text("공지"), text("다른 공지", note = "남는 메모"))
        assertEquals(setOf(empty, noted), runBlocking { review.observe().first() }.captures.map { it.id }.toSet())

        for (capture in listOf(empty, noted)) deleting.delete(thing(capture), asked(thing(capture)), emptySet())

        assertEquals(listOf(noted), runBlocking { review.observe().first() }.captures.map { it.id })
    }

    /** One file is kept for both (D2), so the one cannot go without the other. */
    @Test
    fun `the same bytes taken in twice are told of and go from both`() {
        val first = photo("같은 사진")
        val second = photo("같은 사진")
        val made = task(second, "둘째에서 만든 일")

        val plan = asked(thing(first))
        assertEquals(1, plan.alsoIn)
        assertEquals(listOf(made), plan.made.map { it.id })

        deleting.delete(thing(first), plan, setOf(made))

        assertEquals(emptyList<Thing>(), things(first) + things(second))
        assertEquals(emptySet<String>(), phone.files.all())
    }

    /** The words were in rows that were written again since, in the -wal and in the pages the database keeps free. */
    @Test
    fun `no file of the app holds a word of it, of an Item that went by itself or of an older text of it`() {
        val capture = text("비밀 하나를 적은 글 ".repeat(2_000))
        val made = task(capture, "비밀 하나")
        repeat(20) { at -> phone.items.create(ItemData(ItemKind.NOTE, "남는 메모 $at", body = "나".repeat(5_000), fields = JsonObject(emptyMap()))) }
        phone.items.patch(EntityRef(MutableEntity.ITEM, made), UserData.Drawn(mapOf("title" to JsonPrimitive("비밀 하나")))) { mapOf("title" to JsonPrimitive("고친 제목")) }
        val alone = phone.items.create(ItemData(ItemKind.NOTE, "비밀 하나", body = "비밀 하나 ".repeat(1_000), fields = JsonObject(emptyMap())))
        throwAway(alone)
        assertTrue("the words are in no file, so this shows nothing", filesWith("비밀 하나").size > 1)

        deleting.delete(thing(capture), asked(thing(capture)), setOf(made))
        Trash(phone.owner).deleteForGood(setOf(alone))

        assertEquals(emptyList<String>(), filesWith("비밀 하나"))
        assertEquals("the rest is there", 20, phone.items.items().size)
    }

    /** The files of the app that hold [words] anywhere in their bytes. */
    private fun filesWith(words: String): List<String> {
        val sought = String(words.toByteArray(), Charsets.ISO_8859_1)
        return folder.root.walk().filter { it.isFile && sought in it.readText(Charsets.ISO_8859_1) }.map { it.name }.toList()
    }

    /** What is shortened says that the whole is in the original, which would be a lie. */
    @Test
    fun `an Item that stays, in the trash too, no longer says that the whole is in the original`() {
        val long = "가".repeat(120_000)
        val capture = text(long)
        val shown = task(capture, "남길 일")
        val cut = body(shown)!!
        val trashed = alsoMade(capture, "휴지통의 일", cut).also(::throwAway)
        val untouched = task(text("나".repeat(120_000)), "다른 원본의 일")

        val plan = asked(thing(capture))
        assertEquals(setOf(false, true), plan.made.map { it.isTrashed }.toSet())
        deleting.delete(thing(capture), plan, emptySet())

        assertFalse("the Item stays in the trash", phone.items.items().any { it.id == trashed })
        phone.items.restore(EntityRef(MutableEntity.ITEM, trashed))
        for (id in listOf(shown, trashed)) {
            assertEquals(cut.substringBefore("\n\n("), body(id)!!.substringBefore("\n\n("))
            assertTrue(body(id)!!.takeLast(60), body(id)!!.endsWith("전체가 든 원본은 영구 삭제했습니다.)"))
            assertFalse("a body no form takes", isTooLong(body(id)!!))
        }
        assertTrue(body(untouched)!!.endsWith("전체는 담은 원본에 그대로 있습니다.)"))
    }

    @Test
    fun `an Item made meanwhile is asked about first, and nothing goes before`() {
        val capture = text("강의실이 바뀌었습니다")
        val plan = asked(thing(capture))
        val made = task(capture, "그사이 만든 일")
        val rows = phone.db.everything()

        val changed = deleting.delete(thing(capture), plan, emptySet()) as Deleting.Outcome.Changed

        assertEquals(listOf(made), (changed.answer as Deleting.Answer.Ask).plan.made.map { it.id })
        assertEquals(rows, phone.db.everything())
        assertEquals(1, phone.files.all().size)
    }

    @Test
    fun `what a recording going on holds too stays until it has ended`() {
        val capture = photo("칠판")
        val live = phone.captures.open(Origin(OriginType.RECORD))
        phone.captures.addFile(live, "칠판".byteInputStream(), PHOTO)
        val rows = phone.db.everything()

        assertEquals(Deleting.Answer.Unfinished, deleting.plan(thing(capture)))

        assertEquals(rows, phone.db.everything())
        phone.captures.seal(live)
        assertEquals(1, asked(thing(capture)).alsoIn)
    }

    /** No screen of this phone settles a conflict yet (#316): it is told of and stays. */
    @Test
    fun `an Item a conflict keeps is not deleted along`() {
        val capture = text("휴강 안내")
        val made = task(capture, "두 값이 있는 일")
        phone.db.hold(
            """{"id":"${HubRows.id(2)}","rev":1,"entity_ref":"item:$made","mutation_id":"${HubRows.id(3)}",
                "set":{"title":{"from":"가","to":"나"}},"created_at":"2026-03-02T00:00:00.000Z"}""",
            "conflict_record",
        )

        val plan = asked(thing(capture))
        assertEquals(listOf(true), plan.made.map { it.isHeld })
        deleting.delete(thing(capture), plan, setOf(made))

        assertEquals(listOf(made), phone.items.items().map { it.id })
        assertEquals(emptySet<String>(), phone.files.all())
    }

    @Test
    fun `one that is gone already is said to be, and nothing else goes`() {
        val capture = photo("사진")
        val thing = thing(capture)
        val plan = asked(thing)
        photo("다른 사진")
        deleting.delete(thing, plan, emptySet())

        assertEquals(Deleting.Answer.Gone, deleting.plan(thing))
        assertEquals(Deleting.Outcome.Changed(Deleting.Answer.Gone), deleting.delete(thing, plan, emptySet()))
        assertEquals(1, phone.files.all().size)
    }

    @Test
    fun `a file that cannot be deleted yet is said to be left, and goes as the app looks next`() {
        val capture = photo("사진")
        phone.files.failing = original("사진")

        assertEquals(Deleting.Outcome.Deleted(filesLeft = true), deleting.delete(thing(capture), asked(thing(capture)), emptySet()))

        assertEquals(emptyList<Thing>(), things(capture))
        phone.files.failing = null
        phone.time.pass(Duration.ofDays(1))
        phone.owner.look()
        assertEquals(emptySet<String>(), phone.files.all())
    }

    @Test
    fun `what fails once the rows are gone is no failure of the deletion, and is done as the app looks next`() {
        val capture = photo("사진")
        val statements = phone.db.openHelper.writableDatabase
        statements.execSQL("CREATE TRIGGER disk_full BEFORE DELETE ON purged_blob BEGIN SELECT RAISE(ABORT, 'disk full'); END")

        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(thing(capture), asked(thing(capture)), emptySet()))

        assertEquals(emptyList<Thing>(), things(capture))
        assertEquals(listOf(Trace.EXCERPTS, Trace.NOTIFICATIONS), cleared.map { it.first }.takeLast(2))
        statements.execSQL("DROP TRIGGER disk_full")
        phone.time.pass(Duration.ofDays(1))
        phone.owner.look()
        assertEquals(emptyList<PurgedBlob>(), phone.db.owner().purgedBlobs())
    }

    @Test
    fun `a log that cannot be emptied is no failure of a deletion, and is emptied as the app looks next`() {
        val capture = text("비밀 하나를 적은 글")
        val made = task(capture, "비밀 하나")
        val alone = phone.items.create(ItemData(ItemKind.NOTE, "비밀 하나", fields = JsonObject(emptyMap()))).also(::throwAway)
        phone.logFails = true

        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(thing(capture), asked(thing(capture)), setOf(made)))
        assertEquals(setOf(alone), Trash(phone.owner).deleteForGood(setOf(alone)))

        assertTrue("the log was emptied, so this shows nothing", filesWith("비밀 하나").isNotEmpty())
        phone.logFails = false
        phone.time.pass(Duration.ofDays(1))
        phone.owner.look()
        assertEquals(emptyList<String>(), filesWith("비밀 하나"))
    }

    @Test
    fun `an original no row names goes when it is the one named, and no other does`() {
        val (gone, stays) = listOf("이름 없는 하나", "이름 없는 둘").map { content ->
            photo(content)
            original(content)
        }
        phone.db.lose()
        val unnamed = runBlocking { UnnamedOriginals(phone.owner, phone.files).observe().first() }.things

        val plan = asked(unnamed.single { it.id == gone })
        assertEquals(Deleting.Plan(setOf(gone)), plan)
        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(unnamed.single { it.id == gone }, plan, emptySet()))

        assertEquals(setOf(stays), phone.files.all())
        assertEquals(listOf(stays), phone.owner.unnamed())
        assertEquals("gone already", Deleting.Answer.Gone, deleting.plan(unnamed.single { it.id == gone }))
        // The same file is taken in again, and is no longer one without a record.
        photo("이름 없는 둘")
        assertEquals(Deleting.Answer.Gone, deleting.plan(unnamed.single { it.id == stays }))
    }

    private companion object {
        val PHOTO = NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
    }
}
